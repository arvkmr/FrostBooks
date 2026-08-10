package com.krossreg.frostbooksplayer.core.objects

/**
 * Pure, Android-free folder classification logic extracted from [com.krossreg.frostbooksplayer.core.LibraryBuilderSAF].
 *
 * Decides whether a folder of audio files is a single multi-file BOOK,
 * a COLLECTION of independent books, or EMPTY. All inputs are plain data —
 * no Context, URI, or file I/O.
 */
object FolderClassifier {

    private val partPattern = Regex("""(?i)(part|pt|cd|disc|track|chapter)[ _.\-]?\d{1,3}""")
    private val yearPattern = Regex("""\b(19|20)\d{2}\b""")

    const val SERIES_MIN_DURATION_HOURS = 3.0

    enum class FolderType { BOOK, COLLECTION, EMPTY }

    /**
     * Result of classifying a single M4B file (just the fields needed for
     * the folder-level decision).
     */
    data class M4bVote(val fileName: String, val isPart: Boolean)

    /**
     * Pure series check: returns true when the files look like a series of
     * independent books rather than parts of a single audiobook.
     *
     * @param albums     Album tags from metadata (may be null for unreadable files).
     * @param durationsMs Duration in milliseconds for each file.
     */
    fun looksLikeSeries(albums: List<String?>, durationsMs: List<Long>): Boolean {
        // Heuristic A: distinct album tags
        val normalized = albums.mapNotNull { it?.trim()?.lowercase()?.ifBlank { null } }
        if (normalized.size >= 2 && normalized.distinct().size > 1) return true

        // Heuristic B: average duration per file
        if (durationsMs.isEmpty()) return false
        val avgHours = durationsMs.average() / 3_600_000.0
        return avgHours >= SERIES_MIN_DURATION_HOURS
    }

    /**
     * Pure folder classification — no I/O, no Android dependencies.
     *
     * @param fileNames        Display names of all audio files in the folder.
     * @param m4bVotes         Classification results for each M4B file (from [com.krossreg.frostbooksplayer.core.M4bClassifier.score]).
     * @param isSeries         Result of [looksLikeSeries] for this folder's files.
     * @param isLongSingleFile True if a lone non-M4B file exceeds 30 minutes duration.
     */
    fun classifyFolder(
        fileNames: List<String>,
        m4bVotes: List<M4bVote>,
        isSeries: Boolean = false,
        isLongSingleFile: Boolean = false,
    ): FolderType {
        if (fileNames.isEmpty()) return FolderType.EMPTY

        val m4bCount = m4bVotes.size

        // ── All files are M4B ────────────────────────────────────────────
        if (m4bCount > 0 && m4bCount == fileNames.size) {

            // Single M4B
            if (m4bCount == 1) {
                return if (m4bVotes.first().isPart) FolderType.COLLECTION else FolderType.BOOK
            }

            // Multiple M4Bs: series check dominates
            if (isSeries) return FolderType.COLLECTION

            // Majority vote on part vs whole
            val partVotes = m4bVotes.count { it.isPart }
            return if (partVotes > m4bCount / 2) FolderType.BOOK else FolderType.COLLECTION
        }

        // ── Mixed folder: one M4B among other formats ────────────────────
        if (m4bCount == 1) return FolderType.COLLECTION

        // ── Single non-M4B audio file ────────────────────────────────────
        if (fileNames.size == 1) {
            val name = fileNames.first()
            val looksPart = partPattern.containsMatchIn(name.lowercase()) &&
                    !yearPattern.containsMatchIn(name)
            if (looksPart) return FolderType.COLLECTION
            return if (isLongSingleFile) FolderType.BOOK else FolderType.COLLECTION
        }

        // ── Multiple non-M4B audio files ─────────────────────────────────
        val partCount = fileNames.count { name ->
            val lower = name.lowercase()
            partPattern.containsMatchIn(lower) && !yearPattern.containsMatchIn(lower)
        }
        if (partCount >= fileNames.size / 2) return FolderType.BOOK

        // Ambiguous: if not a series, treat as one multi-file book
        return if (isSeries) FolderType.COLLECTION else FolderType.BOOK
    }
}
