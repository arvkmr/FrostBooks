package com.krossreg.frostbooksplayer.core.objects

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Sequence numbers that a source states explicitly — a `Book 12 -` / `12 - ` prefix in an
 * audiobook's stored title or physical filename. Only stated numbers count: nothing is
 * inferred from alphabetical or date order (which once numbered real book 1 as "Book 03").
 *
 * Used both by Audiobookshelf uploads and by in-app collection views, so a series shows
 * in the same order everywhere the app lists it.
 */
object BookSequence {

    data class Prefix(val number: Int, val width: Int, val title: String)

    private val namedBookPrefix = Regex(
        pattern = """^\s*(?:book|bk|volume|vol)\.?\s*#?\s*(\d{1,4})\s*(?:[-:._]\s*|\s+)(.+?)\s*$""",
        option = RegexOption.IGNORE_CASE,
    )
    private val numericBookPrefix = Regex(
        pattern = """^\s*(\d{1,4})\s*(?:[-:._]\s*|\s+)(.+?)\s*$""",
    )

    /** Parses a leading sequence prefix; null when the value states none. */
    fun parsePrefix(value: String): Prefix? {
        val match = namedBookPrefix.matchEntire(value) ?: numericBookPrefix.matchEntire(value) ?: return null
        val digits = match.groupValues[1]
        val number = digits.toIntOrNull() ?: return null
        val title = match.groupValues[2].trim()
        return title.takeIf { it.isNotBlank() }?.let { Prefix(number, digits.length, it) }
    }

    /**
     * The sequence number this book states, preferring the physical filename over the stored
     * title (some M4B collections embed one repeated title in every file). Null when neither
     * source states a number.
     */
    fun explicitNumberOf(title: String, sourcePaths: List<String>, series: String = ""): Int? {
        val stem = stripSeriesPrefix(singleSourceStem(sourcePaths), series)
        return parsePrefix(stem)?.number ?: parsePrefix(title.trim())?.number
    }

    /**
     * Splits items into those that state an explicit sequence (ascending by number) and the
     * rest, keeping the rest in input order — collection views then apply their own fallback
     * sort to the second half.
     */
    fun <T> splitByStatedSequence(
        items: List<T>,
        numberOf: (T) -> Int?,
    ): Pair<List<T>, List<T>> {
        val numbered = mutableListOf<Pair<Int, T>>()
        val unnumbered = mutableListOf<T>()
        items.forEach { item ->
            val number = numberOf(item)
            if (number != null) numbered.add(number to item) else unnumbered.add(item)
        }
        return numbered.sortedBy { it.first }.map { it.second } to unnumbered
    }

    /**
     * Drops a leading series name from a filename stem so the sequence prefix that follows
     * becomes parseable ("Series 01 - Title" → "01 - Title").
     */
    fun stripSeriesPrefix(value: String, series: String): String {
        if (series.isBlank() || value.length <= series.length) return value
        if (!value.regionMatches(0, series, 0, series.length, ignoreCase = true)) return value
        val boundary = value[series.length]
        if (boundary.isLetterOrDigit()) return value
        return value.drop(series.length).trimStart { it.isWhitespace() || it in "-_:./" }
    }

    /**
     * Stem of the single physical file behind a book (URL-decoded, extension stripped);
     * empty when the book spans several distinct files, since a shared stem is then not
     * per-volume information.
     */
    fun singleSourceStem(paths: List<String>): String {
        val distinctPaths = paths.map(String::trim).filter(String::isNotBlank).distinct()
        if (distinctPaths.size != 1) return ""
        val decoded = runCatching {
            URLDecoder.decode(distinctPaths.single(), StandardCharsets.UTF_8.name())
        }.getOrDefault(distinctPaths.single())
        val leaf = decoded.substringAfterLast('/').substringAfterLast(':')
        val extensionIndex = leaf.lastIndexOf('.')
        return if (extensionIndex > 0) leaf.substring(0, extensionIndex).trim() else leaf.trim()
    }
}
