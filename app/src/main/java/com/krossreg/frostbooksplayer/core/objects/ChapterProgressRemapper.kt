package com.krossreg.frostbooksplayer.core.objects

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

    data class Position(
        val chapterIndex: Int,
        val elapsedSeconds: Float,
    )

    /** Maps one chapter-relative position onto a different chapter layout. */
    fun remapPosition(
        oldChapterDurations: List<Float>,
        oldChapterIndex: Int,
        oldChapterElapsedSeconds: Float,
        newChapterDurations: List<Float>,
    ): Position {
        if (newChapterDurations.isEmpty()) return Position(0, 0F)

        val currentIndex = oldChapterIndex.coerceIn(
            0,
            (oldChapterDurations.size - 1).coerceAtLeast(0),
        )
        var remaining = oldChapterDurations.take(currentIndex)
            .sumOf { it.coerceAtLeast(0F).toDouble() }
            .toFloat()
        remaining += oldChapterElapsedSeconds.coerceAtLeast(0F)

        for (index in newChapterDurations.indices) {
            val duration = newChapterDurations[index].coerceAtLeast(0F)
            if (duration <= 0F) continue
            if (remaining < duration) return Position(index, remaining.coerceAtLeast(0F))
            remaining -= duration
        }

        val lastIndex = newChapterDurations.indexOfLast { it > 0F }
            .takeIf { it >= 0 }
            ?: 0
        return Position(lastIndex, newChapterDurations[lastIndex].coerceAtLeast(0F))
    }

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

        val safeOldIndex = oldCurrentIndex.coerceIn(
            0,
            (oldChapters.size - 1).coerceAtLeast(0),
        )
        val position = remapPosition(
            oldChapterDurations = oldChapters.map { it.durationSeconds },
            oldChapterIndex = safeOldIndex,
            oldChapterElapsedSeconds = oldChapters.getOrNull(safeOldIndex)?.elapsedSeconds ?: 0F,
            newChapterDurations = newChapterDurations,
        )

        val remapped = MutableList(newChapterDurations.size) { 0f }
        for (index in 0 until position.chapterIndex) {
            remapped[index] = newChapterDurations[index].coerceAtLeast(0F)
        }
        remapped[position.chapterIndex] = position.elapsedSeconds
        return Result(position.chapterIndex, remapped)
    }
}
