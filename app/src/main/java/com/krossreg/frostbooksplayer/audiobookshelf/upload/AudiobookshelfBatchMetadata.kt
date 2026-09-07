package com.krossreg.frostbooksplayer.audiobookshelf.upload

import com.krossreg.frostbooksplayer.core.objects.NaturalOrder
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Metadata available before a local audiobook is turned into an ABS upload request. */
internal data class AbsBatchUploadCandidate(
    val audioBookId: Long,
    val title: String,
    val author: String,
    val sourcePaths: List<String>,
    val series: String = "",
)

/**
 * Builds independent ABS metadata for every book in a selected local collection.
 *
 * Some M4B collections contain the same embedded title in every file. In that case the physical
 * filename is the only reliable per-volume title. The selected collection supplies the series and
 * the resulting titles follow the library's `Book 01 - Title` convention.
 */
internal fun resolveAbsBatchUploadBooks(
    candidates: List<AbsBatchUploadCandidate>,
    seriesName: String,
): List<AbsBatchUploadBook> = candidates
    .groupBy { it.series.trim().ifBlank { seriesName.trim() } }
    .toSortedMap(NaturalOrder.comparator)
    .flatMap { (series, seriesCandidates) -> resolveSeries(seriesCandidates, series) }

private fun resolveSeries(
    candidates: List<AbsBatchUploadCandidate>,
    series: String,
): List<AbsBatchUploadBook> {
    val duplicateTitleCounts = candidates
        .map { it.title.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotBlank() }
        .groupingBy { it }
        .eachCount()

    val resolved = candidates.map { candidate ->
        val storedTitle = candidate.title.trim()
        val sourceTitle = stripSeriesPrefix(singleSourceStem(candidate.sourcePaths), series)
        val storedParts = parseBookPrefix(storedTitle)
        val sourceParts = parseBookPrefix(sourceTitle)
        val embeddedTitleIsRepeated = duplicateTitleCounts[
            candidate.title.trim().lowercase(Locale.ROOT)
        ]?.let { it > 1 } == true
        val ownTitle = when {
            (embeddedTitleIsRepeated || storedTitle.isBlank()) && sourceTitle.isNotBlank() ->
                sourceParts?.title ?: sourceTitle
            storedTitle.isNotBlank() -> storedParts?.title ?: storedTitle
            else -> "Untitled"
        }

        ResolvedBook(
            candidate = candidate,
            title = ownTitle.trim().ifBlank { "Untitled" },
            explicitSequence = sourceParts ?: storedParts,
            sortKey = sourceTitle.ifBlank { storedTitle.ifBlank { ownTitle } },
        )
    }.sortedWith { left, right ->
        val leftSequence = left.explicitSequence?.number
        val rightSequence = right.explicitSequence?.number
        when {
            leftSequence != null && rightSequence != null && leftSequence != rightSequence ->
                leftSequence.compareTo(rightSequence)
            leftSequence != null && rightSequence == null -> -1
            leftSequence == null && rightSequence != null -> 1
            else -> NaturalOrder.compare(left.sortKey, right.sortKey)
        }
    }

    val usedSequences = mutableSetOf<Int>()
    var nextSequence = 1
    val numbered = resolved.map { book ->
        val explicit = book.explicitSequence?.number
        val sequence = if (explicit != null && explicit > 0 && usedSequences.add(explicit)) {
            explicit
        } else {
            while (nextSequence in usedSequences) nextSequence++
            nextSequence.also {
                usedSequences += it
                nextSequence++
            }
        }
        NumberedBook(book, sequence)
    }
    val numberWidth = maxOf(
        2,
        numbered.maxOfOrNull { it.sequence.toString().length } ?: 2,
        resolved.maxOfOrNull { it.explicitSequence?.width ?: 0 } ?: 0,
    )

    return numbered.map { numberedBook ->
        val book = numberedBook.book
        val numberedTitle = "Book ${numberedBook.sequence.toString().padStart(numberWidth, '0')} - ${book.title}"
        AbsBatchUploadBook(
            audioBookId = book.candidate.audioBookId,
            title = if (series.isBlank() && book.explicitSequence == null) book.title else numberedTitle,
            author = book.candidate.author.trim(),
            series = series,
        )
    }
}

private data class BookPrefix(
    val number: Int,
    val width: Int,
    val title: String,
)

private data class ResolvedBook(
    val candidate: AbsBatchUploadCandidate,
    val title: String,
    val explicitSequence: BookPrefix?,
    val sortKey: String,
)

private data class NumberedBook(
    val book: ResolvedBook,
    val sequence: Int,
)

private val namedBookPrefix = Regex(
    pattern = """^\s*(?:book|bk|volume|vol)\s*#?\s*(\d{1,4})\s*(?:[-:._]\s*|\s+)(.+?)\s*$""",
    option = RegexOption.IGNORE_CASE,
)
private val numericBookPrefix = Regex(
    pattern = """^\s*(\d{1,4})\s*(?:[-:._]\s*|\s+)(.+?)\s*$""",
)

private fun parseBookPrefix(value: String): BookPrefix? {
    val match = namedBookPrefix.matchEntire(value) ?: numericBookPrefix.matchEntire(value) ?: return null
    val digits = match.groupValues[1]
    val number = digits.toIntOrNull() ?: return null
    val title = match.groupValues[2].trim()
    return title.takeIf { it.isNotBlank() }?.let { BookPrefix(number, digits.length, it) }
}

private fun stripSeriesPrefix(value: String, series: String): String {
    if (series.isBlank() || value.length <= series.length) return value
    if (!value.regionMatches(0, series, 0, series.length, ignoreCase = true)) return value
    val boundary = value[series.length]
    if (boundary.isLetterOrDigit()) return value
    return value.drop(series.length).trimStart { it.isWhitespace() || it in "-_:./" }
}

private fun singleSourceStem(paths: List<String>): String {
    val distinctPaths = paths.map(String::trim).filter(String::isNotBlank).distinct()
    if (distinctPaths.size != 1) return ""
    val decoded = runCatching {
        URLDecoder.decode(distinctPaths.single(), StandardCharsets.UTF_8.name())
    }.getOrDefault(distinctPaths.single())
    val leaf = decoded.substringAfterLast('/').substringAfterLast(':')
    val extensionIndex = leaf.lastIndexOf('.')
    return if (extensionIndex > 0) leaf.substring(0, extensionIndex).trim() else leaf.trim()
}
