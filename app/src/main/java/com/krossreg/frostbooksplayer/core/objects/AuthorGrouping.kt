package com.krossreg.frostbooksplayer.core.objects

import kotlin.math.abs
import kotlin.math.floor

/**
 * Pure, Android-free grouping of author names.
 *
 * Real-world libraries spell the same author many ways — "J.K. Rowling",
 * "JK Rowling", "J. K. Rowling", "Rowling, J.K." — and we want those to collapse
 * into a single author tile. [group] clusters items whose author names are "very
 * similar" (differing only in punctuation, spacing, token order, collapsed
 * initials, or small typos) and picks a single display name per cluster.
 *
 * No Android dependencies, so it is unit-tested under src/test/.
 */
object AuthorGrouping {

    data class Cluster<T>(val displayName: String, val items: List<T>)

    /** Two normalized names this close (1.0 == identical) are treated as the same author. */
    private const val SIMILARITY_THRESHOLD = 0.86

    /**
     * Canonical comparison key: trimmed, lower-cased, with every non-alphanumeric
     * character folded to a single space and runs of spaces collapsed. So
     * "J.K. Rowling" and "J. K.  Rowling" both normalize to "j k rowling".
     */
    fun normalize(name: String): String {
        val sb = StringBuilder(name.length)
        var separatorPending = false
        for (c in name) {
            if (c.isLetterOrDigit()) {
                if (separatorPending && sb.isNotEmpty()) sb.append(' ')
                sb.append(c.lowercaseChar())
                separatorPending = false
            } else if (sb.isNotEmpty()) {
                separatorPending = true
            }
        }
        return sb.toString()
    }

    /** True when two author names are close enough to be the same person. */
    fun areSimilar(a: String, b: String): Boolean {
        val matcher = SimilarityMatcher()
        return matcher.areSimilar(NormalizedName(a), NormalizedName(b))
    }

    /**
     * Cluster [items] by author name. Items whose names are [areSimilar] land in the
     * same cluster; each cluster's [Cluster.displayName] is the most common original
     * spelling (ties broken by the longest, then alphabetically), so accents and
     * proper capitalization survive.
     */
    fun <T> group(items: List<T>, nameOf: (T) -> String): List<Cluster<T>> {
        if (items.isEmpty()) return emptyList()

        // Collapse exact spellings first. A large library commonly contains hundreds of books
        // but only dozens of author spellings; fuzzy matching every book against every prior
        // book made this path quadratic and allocated strings, sets and Levenshtein arrays for
        // every comparison.
        val variantsByName = LinkedHashMap<String, MutableList<T>>()
        for (item in items) {
            variantsByName.getOrPut(nameOf(item).trim()) { mutableListOf() }.add(item)
        }

        val matcher = SimilarityMatcher()
        val buckets = mutableListOf<MutableList<NameVariant<T>>>()
        variantsByName.forEach { (name, members) ->
            val variant = NameVariant(name, NormalizedName(name), members)
            val idx = buckets.indexOfFirst { bucket ->
                bucket.any { matcher.areSimilar(it.normalized, variant.normalized) }
            }
            if (idx >= 0) {
                buckets[idx].add(variant)
            } else {
                buckets.add(mutableListOf(variant))
            }
        }

        return buckets.map { variants ->
            val memberCount = variants.sumOf { it.items.size }
            val members = ArrayList<T>(memberCount)
            variants.forEach { members.addAll(it.items) }
            Cluster(pickDisplayName(variants), members)
        }
    }

    private fun <T> pickDisplayName(variants: List<NameVariant<T>>): String =
        variants
            .sortedWith(
                compareByDescending<NameVariant<T>> { it.items.size }
                    .thenByDescending { it.name.length }
                    .thenBy { it.name }
            )
            .first().name

    private data class NameVariant<T>(
        val name: String,
        val normalized: NormalizedName,
        val items: MutableList<T>,
    )

    private class NormalizedName(original: String) {
        val value = normalize(original)
        val tokens = value.splitToSequence(' ').filter(String::isNotEmpty).toSet()
        val collapsed = value.filterNot(Char::isWhitespace)
    }

    /** Reuses its edit-distance buffers across all comparisons in one grouping pass. */
    private class SimilarityMatcher {
        private var previous = IntArray(0)
        private var current = IntArray(0)

        fun areSimilar(a: NormalizedName, b: NormalizedName): Boolean {
            if (a.value.isEmpty() || b.value.isEmpty()) return a.value == b.value
            if (a.value == b.value || a.tokens == b.tokens || a.collapsed == b.collapsed) return true

            val maxLength = maxOf(a.value.length, b.value.length)
            val maxDistance = floor(maxLength * (1.0 - SIMILARITY_THRESHOLD)).toInt()
            if (abs(a.value.length - b.value.length) > maxDistance) return false
            return levenshtein(a.value, b.value) <= maxDistance
        }

        private fun levenshtein(a: String, b: String): Int {
            ensureCapacity(b.length + 1)
            for (j in 0..b.length) previous[j] = j
            for (i in 1..a.length) {
                current[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    current[j] = minOf(
                        current[j - 1] + 1,
                        previous[j] + 1,
                        previous[j - 1] + cost,
                    )
                }
                val swap = previous
                previous = current
                current = swap
            }
            return previous[b.length]
        }

        private fun ensureCapacity(size: Int) {
            if (previous.size >= size) return
            previous = IntArray(size)
            current = IntArray(size)
        }
    }
}
