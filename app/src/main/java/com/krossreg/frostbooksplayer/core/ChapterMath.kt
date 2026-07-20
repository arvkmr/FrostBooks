package com.krossreg.frostbooksplayer.core

/**
 * Pure, Android-free chapter arithmetic — operates only on [AudioFile] lists.
 */
object ChapterMath {

    /** Sum of all chapter durations in seconds. */
    fun calculateTotalDuration(files: List<AudioFile>): Float {
        return files.sumOf { it.durationinSecs.toDouble() }.toFloat()
    }

    /**
     * Uses the player's reported duration when a sole chapter has no usable
     * scanned duration. For books with multiple logical chapters, the player
     * duration can describe the whole physical M4B, so it must not be used as a
     * chapter-duration fallback there.
     */
    fun calculateEffectiveTotalDuration(
        files: List<AudioFile>,
        currentFile: AudioFile?,
        reportedCurrentDuration: Float,
    ): Float {
        val scannedDuration = calculateTotalDuration(files)
        if (files.size != 1 || scannedDuration.isFinite() && scannedDuration > 0f) {
            return scannedDuration
        }

        val soleChapter = files.single()
        val isCurrentChapter = currentFile != null &&
            soleChapter.path == currentFile.path &&
            soleChapter.startTimeMs == currentFile.startTimeMs
        return if (
            isCurrentChapter &&
            reportedCurrentDuration.isFinite() &&
            reportedCurrentDuration > 0f
        ) {
            reportedCurrentDuration
        } else {
            scannedDuration
        }
    }

    /** Book-global elapsed time given the current chapter and position within it. */
    fun calculateTotalElapsed(
        files: List<AudioFile>,
        currentFile: AudioFile,
        chapterElapsed: Float
    ): Float {
        val index = files.indexOfFirst {
            it.path == currentFile.path && it.startTimeMs == currentFile.startTimeMs
        }
        if (index == -1) return chapterElapsed

        var total = 0f
        for (i in 0 until index) {
            total += files[i].durationinSecs
        }
        total += chapterElapsed
        return total
    }

    /**
     * Maps a book-global seek position (in seconds) to a (trackIndex, offsetInTrack) pair.
     * Returns null if the book has no chapters or the position is outside the book.
     */
    fun seekToChapter(files: List<AudioFile>, totalSeconds: Float): Pair<Int, Float>? {
        if (files.isEmpty()) return null
        var remaining = totalSeconds
        for (i in files.indices) {
            val file = files[i]
            if (remaining < file.durationinSecs) {
                return i to remaining
            }
            remaining -= file.durationinSecs
        }
        // Beyond last chapter: return end of last track
        val lastIndex = files.size - 1
        return lastIndex to files[lastIndex].durationinSecs
    }

    /** True when every chapter is fully played (within 2 seconds of full duration). */
    fun allChaptersFinished(files: List<AudioFile>): Boolean {
        return files.all { it.elapsedSeconds >= it.durationinSecs - 2 && it.durationinSecs > 0 }
    }
}
