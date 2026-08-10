package com.krossreg.frostbooksplayer.core.objects

import kotlin.text.iterator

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
        for (c in name.trim().lowercase()) {
            if (c.isLetterOrDigit()) sb.append(c) else sb.append(' ')
        }
        return sb.toString().split(' ').filter { it.isNotEmpty() }.joinToString(" ")
    }

    /** True when two author names are close enough to be the same person. */
    fun areSimilar(a: String, b: String): Boolean {
        val na = normalize(a)
        val nb = normalize(b)
        if (na.isEmpty() || nb.isEmpty()) return na == nb
        if (na == nb) return true
        // Same set of name tokens regardless of order: "King, Stephen" ~ "Stephen King".
        val ta = na.split(' ').toSet()
        val tb = nb.split(' ').toSet()
        if (ta == tb) return true
        // Collapsed initials: "j k rowling" ~ "jk rowling".
        if (na.replace(" ", "") == nb.replace(" ", "")) return true
        // Small typos / spelling drift.
        return similarityRatio(na, nb) >= SIMILARITY_THRESHOLD
    }

    /**
     * Cluster [items] by author name. Items whose names are [areSimilar] land in the
     * same cluster; each cluster's [Cluster.displayName] is the most common original
     * spelling (ties broken by the longest, then alphabetically), so accents and
     * proper capitalization survive.
     */
    fun <T> group(items: List<T>, nameOf: (T) -> String): List<Cluster<T>> {
        val members = mutableListOf<MutableList<T>>()
        val names = mutableListOf<MutableList<String>>()
        for (item in items) {
            val name = nameOf(item)
            val idx = names.indexOfFirst { bucket -> bucket.any { areSimilar(it, name) } }
            if (idx >= 0) {
                members[idx].add(item)
                names[idx].add(name)
            } else {
                members.add(mutableListOf(item))
                names.add(mutableListOf(name))
            }
        }
        return members.indices.map { i -> Cluster(pickDisplayName(names[i]), members[i]) }
    }

    private fun pickDisplayName(names: List<String>): String =
        names.map { it.trim() }
            .groupingBy { it }.eachCount().entries
            .sortedWith(
                compareByDescending<Map.Entry<String, Int>> { it.value }
                    .thenByDescending { it.key.length }
                    .thenBy { it.key }
            )
            .first().key

    private fun similarityRatio(a: String, b: String): Double {
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 1.0
        return 1.0 - levenshtein(a, b).toDouble() / maxLen
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    curr[j - 1] + 1,      // insertion
                    prev[j] + 1,          // deletion
                    prev[j - 1] + cost    // substitution
                )
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[b.length]
    }
}
