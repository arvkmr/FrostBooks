package com.krossreg.frostbooksplayer.audiobookshelf.upload

import com.krossreg.frostbooksplayer.core.objects.BookSequence
import com.krossreg.frostbooksplayer.core.objects.NaturalOrder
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
 * filename is the only reliable per-volume title. A `Book N`/`01 -` prefix is honored only when
 * the filename or the stored title states it explicitly; books without a stated number keep
 * their plain title so Audiobookshelf's own match can fill the real series order (numbering
 * alphabetically once put actual book 1 into a "Book 03" folder).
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
        val sourceTitle = BookSequence.stripSeriesPrefix(
            BookSequence.singleSourceStem(candidate.sourcePaths),
            series,
        )
        val storedParts = BookSequence.parsePrefix(storedTitle)
        val sourceParts = BookSequence.parsePrefix(sourceTitle)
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

    val numberWidth = maxOf(
        2,
        resolved.maxOfOrNull { it.explicitSequence?.width ?: 0 } ?: 0,
    )

    val usedTitles = mutableSetOf<String>()
    return resolved.map { book ->
        val title = book.explicitSequence
            ?.let { "Book ${it.number.toString().padStart(numberWidth, '0')} - ${book.title}" }
            ?: book.title
        AbsBatchUploadBook(
            audioBookId = book.candidate.audioBookId,
            title = title.withDistinctSuffix(usedTitles),
            author = book.candidate.author.trim(),
            series = series,
        )
    }
}

/**
 * Two books with identical upload titles would land in the same server folder and merge into a
 * single item. A counter suffix keeps them apart without implying any series order.
 */
private fun String.withDistinctSuffix(used: MutableSet<String>): String {
    if (used.add(lowercase(Locale.ROOT))) return this
    var counter = 2
    while (!used.add("$this ($counter)".lowercase(Locale.ROOT))) counter++
    return "$this ($counter)"
}

private data class ResolvedBook(
    val candidate: AbsBatchUploadCandidate,
    val title: String,
    val explicitSequence: BookSequence.Prefix?,
    val sortKey: String,
)
