package com.krossreg.frostbooksplayer.core.listenread

import com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity
import java.security.MessageDigest

data class ListenReadAlignment(
    val audioBookId: Long,
    val audioChapterIndex: Int,
    val segmentStartMs: Long,
    val segmentEndMs: Long,
    val ebookRowId: Int,
    val ebookChapterIndex: Int,
    val paragraphStart: Int,
    val paragraphEnd: Int,
    val score: Float,
    val transcript: String = "",
    val confidence: Float = 0f,
)

enum class ListenReadChapterStatus {
    PENDING,
    DOWNLOADING_MODELS,
    TRANSCRIBING,
    ALIGNING,
    COMPLETE,
    FAILED,
}

data class ListenReadProgress(
    val status: ListenReadChapterStatus,
    val progressPercent: Int = 0,
    val message: String? = null,
)

object ListenReadConfig {
    /** Sentinel for "no audiobook"; real ids are random or hashed Longs and may be negative. */
    const val NO_AUDIOBOOK_ID = Long.MIN_VALUE
    const val MODEL_REVISION = "speech-android-0.0.15-parakeet-eou-int8"
    const val MODEL_DOWNLOAD_CONSENT = "listen_read_model_download_consent"
    const val WORK_NAME = "listen-read-transcription"
    const val CURRENT_POSITION_MS = "current_position_ms"
    const val AUDIOBOOK_ID = "audio_book_id"
    const val CHAPTER_INDEX = "chapter_index"
    const val EBOOK_ID = "ebook_id"
    const val TARGET_SEGMENT_MS = 12_000L
    const val MIN_SEGMENT_MS = 6_000L
    const val MAX_SEGMENT_MS = 18_000L
}

/** Keeps the active playback chapter plus one completed chapter behind it. */
object ListenReadCacheRetention {
    const val CHAPTERS_BEHIND = 1

    fun oldestChapterToKeep(currentChapterIndex: Int): Int =
        (currentChapterIndex - CHAPTERS_BEHIND).coerceAtLeast(0)

    fun shouldKeep(chapterIndex: Int, currentChapterIndex: Int): Boolean =
        chapterIndex >= oldestChapterToKeep(currentChapterIndex)
}

object ListenReadBacklogPlanner {
    fun targetChapters(currentChapter: Int, chapterCount: Int): List<Int> {
        if (currentChapter !in 0 until chapterCount) return emptyList()
        return (currentChapter..minOf(currentChapter + 2, chapterCount - 1)).toList()
    }
}

data class ListenReadProcessingRange(
    val startMs: Long,
    val endMs: Long,
)

data class ListenReadChapterPlan(
    val ahead: List<ListenReadProcessingRange>,
    val backfill: List<ListenReadProcessingRange>,
)

/**
 * Orders chapter work so transcription cannot spend a long time backfilling audio
 * behind the listener while playback runs beyond the initial urgent window.
 */
object ListenReadRangePlanner {
    fun urgentFirst(
        currentPositionMs: Long?,
        durationMs: Long,
        behindMs: Long = 6_000L,
        aheadMs: Long = 30_000L,
    ): List<ListenReadProcessingRange> {
        val plan = urgentFirstPlan(currentPositionMs, durationMs, behindMs, aheadMs)
        return plan.ahead + plan.backfill
    }

    /**
     * Same urgent-first order, split so the already-listened backfill of one chapter
     * can be deferred behind the ahead work of the chapters playback is about to
     * enter. A chapter transition then finds its alignments ready instead of
     * waiting for the previous chapter's history to finish.
     */
    fun urgentFirstPlan(
        currentPositionMs: Long?,
        durationMs: Long,
        behindMs: Long = 6_000L,
        aheadMs: Long = 30_000L,
    ): ListenReadChapterPlan {
        if (durationMs <= 0L) return ListenReadChapterPlan(emptyList(), emptyList())
        if (currentPositionMs == null) {
            return ListenReadChapterPlan(listOf(ListenReadProcessingRange(0L, durationMs)), emptyList())
        }

        val position = currentPositionMs.coerceIn(0L, durationMs)
        val urgentStart = (position - behindMs).coerceAtLeast(0L)
        val urgentEnd = (position + aheadMs).coerceAtMost(durationMs)
        return ListenReadChapterPlan(
            ahead = buildList {
                if (urgentEnd > urgentStart) add(ListenReadProcessingRange(urgentStart, urgentEnd))
                // Stay ahead of playback before filling the already-listened portion.
                if (urgentEnd < durationMs) add(ListenReadProcessingRange(urgentEnd, durationMs))
            },
            backfill = if (urgentStart > 0L) {
                listOf(ListenReadProcessingRange(0L, urgentStart))
            } else {
                emptyList()
            },
        )
    }
}

/** Prevents the player and reader callbacks from replacing the same worker twice. */
class ListenReadScheduleGate(
    private val duplicateWindowMs: Long = 10_000L,
    private val nearbyPositionMs: Long = 3_000L,
) {
    private var lastAudioBookId = -1L
    private var lastChapterIndex = -1
    private var lastPositionMs = -1L
    private var lastRequestElapsedMs = -1L

    @Synchronized
    fun shouldEnqueue(
        audioBookId: Long,
        chapterIndex: Int,
        positionMs: Long,
        nowElapsedMs: Long,
    ): Boolean {
        val elapsed = nowElapsedMs - lastRequestElapsedMs
        val duplicate = audioBookId == lastAudioBookId &&
            chapterIndex == lastChapterIndex &&
            elapsed in 0..duplicateWindowMs &&
            kotlin.math.abs(positionMs - lastPositionMs) <= nearbyPositionMs
        if (duplicate) return false
        lastAudioBookId = audioBookId
        lastChapterIndex = chapterIndex
        lastPositionMs = positionMs
        lastRequestElapsedMs = nowElapsedMs
        return true
    }
}

object ListenReadChapterFingerprint {
    fun create(chapter: AudioBookFileEntity): String {
        val value = listOf(
            chapter.path,
            chapter.startTimeMs,
            chapter.durationInSecs,
            chapter.size,
            ListenReadConfig.MODEL_REVISION,
        ).joinToString("|")
        return MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}

object ListenReadPlaybackPosition {
    fun isSeek(previousMs: Long?, currentMs: Long, thresholdMs: Long = 8_000L): Boolean =
        previousMs != null && kotlin.math.abs(currentMs - previousMs) > thresholdMs

    fun isPlaybackDiscontinuity(
        previousPositionMs: Long?,
        currentPositionMs: Long,
        previousUpdateElapsedMs: Long?,
        currentUpdateElapsedMs: Long,
        playbackSpeed: Float,
        isPlaying: Boolean,
        thresholdMs: Long = 8_000L,
    ): Boolean {
        if (previousPositionMs == null || previousUpdateElapsedMs == null) return false
        val wallDeltaMs = (currentUpdateElapsedMs - previousUpdateElapsedMs).coerceAtLeast(0L)
        val expectedDeltaMs = if (isPlaying) {
            (wallDeltaMs * playbackSpeed.coerceAtLeast(0f)).toLong()
        } else {
            0L
        }
        val actualDeltaMs = currentPositionMs - previousPositionMs
        return kotlin.math.abs(actualDeltaMs - expectedDeltaMs) > thresholdMs
    }

    fun findContaining(
        alignments: List<ListenReadAlignment>,
        positionMs: Long,
    ): ListenReadAlignment? {
        var low = 0
        var high = alignments.lastIndex
        while (low <= high) {
            val middle = (low + high) ushr 1
            val candidate = alignments[middle]
            when {
                positionMs < candidate.segmentStartMs -> high = middle - 1
                positionMs >= candidate.segmentEndMs -> low = middle + 1
                else -> return candidate
            }
        }
        return null
    }

    /**
     * Returns the exact containing alignment, or the newest reliable alignment
     * already passed by playback. Progress callbacks may be delayed long enough
     * to skip an entire short segment, so containment alone loses valid updates.
     * The age cap is generous: while the worker catches up after a restart or
     * system kill, a lagging-but-moving highlight beats a frozen one.
     */
    fun findCurrentOrPrevious(
        alignments: List<ListenReadAlignment>,
        positionMs: Long,
        maxPreviousAgeMs: Long = 120_000L,
    ): ListenReadAlignment? {
        var low = 0
        var high = alignments.lastIndex
        var newest: ListenReadAlignment? = null
        while (low <= high) {
            val middle = (low + high) ushr 1
            val candidate = alignments[middle]
            if (candidate.segmentStartMs <= positionMs) {
                newest = candidate
                low = middle + 1
            } else {
                high = middle - 1
            }
        }
        return newest?.takeIf { positionMs - it.segmentEndMs <= maxPreviousAgeMs }
    }
}
