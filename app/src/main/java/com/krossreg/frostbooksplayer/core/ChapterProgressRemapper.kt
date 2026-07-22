package com.krossreg.frostbooksplayer.core

/**
 * Maps a saved book-global position onto a newly extracted chapter layout.
 *
 * Re-indexing an audiobook can replace one fallback file with many embedded
 * chapters. Progress is stored per chapter, so keeping only the old chapter
 * index would resume the listener at the wrong point.
 */
object ChapterProgressRemapper {

    data class ChapterProgress(
        val durationSeconds: Float,
        val elapsedSeconds: Float = 0f,
    )

    data class Result(
        val currentIndex: Int,
        val elapsedSeconds: List<Float>,
    )

    fun remap(
        oldChapters: List<ChapterProgress>,
        oldCurrentIndex: Int,
        newChapterDurations: List<Float>,
        isFinished: Boolean,
    ): Result {
        if (newChapterDurations.isEmpty()) return Result(0, emptyList())

        if (isFinished) {
            return Result(
                currentIndex = newChapterDurations.lastIndex,
                elapsedSeconds = newChapterDurations.map { it.coerceAtLeast(0f) },
            )
        }

        val currentIndex = oldCurrentIndex.coerceIn(0, (oldChapters.size - 1).coerceAtLeast(0))
        var globalElapsed = oldChapters.take(currentIndex)
            .sumOf { it.durationSeconds.coerceAtLeast(0f).toDouble() }
            .toFloat()
        globalElapsed += oldChapters.getOrNull(currentIndex)
            ?.elapsedSeconds
            ?.coerceAtLeast(0f)
            ?: 0f

        val remapped = MutableList(newChapterDurations.size) { 0f }
        var remaining = globalElapsed
        var mappedIndex = 0

        for (index in newChapterDurations.indices) {
            val duration = newChapterDurations[index].coerceAtLeast(0f)
            if (duration <= 0f) continue

            if (remaining < duration) {
                remapped[index] = remaining.coerceAtLeast(0f)
                mappedIndex = index
                return Result(mappedIndex, remapped)
            }

            remapped[index] = duration
            remaining -= duration
            mappedIndex = index
        }

        return Result(mappedIndex, remapped)
    }
}
