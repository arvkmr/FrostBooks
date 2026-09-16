package com.krossreg.frostbooksplayer.core.listenread

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import audio.soniqo.speech.ModelManager
import audio.soniqo.speech.SttModel
import audio.soniqo.speech.TtsModel
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.ListenReadDao
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ListenReadCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: ListenReadDao,
) {
    val isSupported: Boolean
        get() = Process.is64Bit()

    val hasModelDownloadConsent: Boolean
        get() = preferences().getBoolean(ListenReadConfig.MODEL_DOWNLOAD_CONSENT, false)

    val modelsReady: Boolean
        get() = isSupported && ModelManager.areModelsReady(
            context,
            sttModel = SttModel.PARAKEET_EOU,
            ttsModel = TtsModel.POCKET,
        )

    val plannedModelBytes: Long
        get() = if (!isSupported) 0 else ModelManager.plannedModelBytes(
            context,
            sttModel = SttModel.PARAKEET_EOU,
            ttsModel = TtsModel.POCKET,
        )

    fun grantModelDownloadConsent() {
        preferences().edit().putBoolean(ListenReadConfig.MODEL_DOWNLOAD_CONSENT, true).apply()
    }

    /**
     * Marks the Listen & Read reader for [audioBookId] as open. Together with the
     * playback session this gates transcription: work runs while the reader is
     * visible or its audiobook is actively playing.
     */
    fun beginReaderSession(audioBookId: Long) = beginSession(audioBookId)

    /** Ends the session when it is still owned by [audioBookId]; true when it was. */
    fun endReaderSession(audioBookId: Long): Boolean = endSession(audioBookId)

    /**
     * Called when audiobook playback is active (playing, or stalled on streaming
     * data mid-listen). Transcription then keeps running for backgrounded
     * listening, building the transcript cache that makes later resumption
     * seamless — the reader does not need to be on screen.
     */
    fun onPlaybackActive(audioBookId: Long) = beginPlaybackSession(audioBookId)

    /**
     * Called when playback stops or pauses. Transcription ends with listening
     * unless the reader is still open for it.
     */
    fun onPlaybackIdle(audioBookId: Long) {
        if (endPlaybackSession(audioBookId) && !readerSessionCovers(audioBookId)) {
            cancelScheduledWork()
        }
    }

    /** Stops the foreground transcription worker, e.g. when the reader closes. */
    fun cancelScheduledWork() {
        WorkManager.getInstance(context).cancelUniqueWork(ListenReadConfig.WORK_NAME)
    }

    suspend fun scheduleIfLinked(audioBookId: Long, chapterIndex: Int, currentPositionMs: Long) {
        if (!isSupported || !hasModelDownloadConsent || dao.getLinkedEbook(audioBookId) == null) return
        notePlaybackChapter(audioBookId, chapterIndex)
        val oldestChapterToKeep = ListenReadCacheRetention.oldestChapterToKeep(chapterIndex)
        val deletedRows = dao.pruneCacheBeforeChapter(audioBookId, oldestChapterToKeep)
        if (deletedRows > 0) {
            Log.i(
                TAG,
                "cache pruned audiobook=$audioBookId currentChapter=$chapterIndex " +
                    "oldestKept=$oldestChapterToKeep rows=$deletedRows",
            )
        }
        schedule(audioBookId, chapterIndex, currentPositionMs)
    }

    fun schedule(audioBookId: Long, chapterIndex: Int, currentPositionMs: Long) {
        if (!isSupported || !hasModelDownloadConsent) return
        if (!sessionCovers(audioBookId)) {
            Log.d(TAG, "schedule suppressed: no reader or playback session audiobook=$audioBookId")
            return
        }
        val safePositionMs = currentPositionMs.coerceAtLeast(0L)
        if (safePositionMs != currentPositionMs) {
            Log.w(TAG, "invalid schedule position corrected audiobook=$audioBookId chapter=$chapterIndex requested=$currentPositionMs")
        }
        if (isCoveredByScheduledPlan(audioBookId, chapterIndex, safePositionMs)) {
            Log.d(
                TAG,
                "schedule suppressed: worker plan already covers it " +
                    "audiobook=$audioBookId chapter=$chapterIndex positionMs=$safePositionMs",
            )
            return
        }
        if (!SCHEDULE_GATE.shouldEnqueue(audioBookId, chapterIndex, safePositionMs, SystemClock.elapsedRealtime())) {
            Log.d(TAG, "duplicate schedule suppressed audiobook=$audioBookId chapter=$chapterIndex positionMs=$safePositionMs")
            return
        }
        noteScheduledPlan(audioBookId, chapterIndex, safePositionMs)
        val request = OneTimeWorkRequestBuilder<ListenReadTranscriptionWorker>()
            .setConstraints(Constraints.Builder().setRequiresStorageNotLow(true).build())
            .setInputData(
                Data.Builder()
                    .putLong(ListenReadConfig.AUDIOBOOK_ID, audioBookId)
                    .putInt(ListenReadConfig.CHAPTER_INDEX, chapterIndex)
                    .putLong(ListenReadConfig.CURRENT_POSITION_MS, safePositionMs)
                    .build(),
            )
            .addTag(ListenReadConfig.WORK_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            ListenReadConfig.WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
        Log.i(TAG, "worker scheduled audiobook=$audioBookId chapter=$chapterIndex positionMs=$safePositionMs")
    }

    private fun preferences() = context.getSharedPreferences(
        context.getString(R.string.preferences_open_books),
        Context.MODE_PRIVATE,
    )

    companion object {
        private const val TAG = "ListenRead"

        /** Matches the backlog the worker plans around its requested chapter. */
        internal const val BACKLOG_CHAPTERS = 2

        /**
         * A same-chapter request beyond this distance from the planned position is a
         * real seek: re-plan so the urgent window follows the listener again.
         */
        internal const val SEEK_REPRIORITIZE_MS = 120_000L

        private val READER_SESSION = AtomicLong(ListenReadConfig.NO_AUDIOBOOK_ID)
        private val PLAYBACK_SESSION = AtomicLong(ListenReadConfig.NO_AUDIOBOOK_ID)
        private val PLAYBACK_CHAPTER = AtomicReference<PlaybackChapter?>()

        // Shared by every coordinator instance so the player-side listener (which
        // cannot use Hilt) dedupes against the reader-side schedules.
        private val SCHEDULE_GATE = ListenReadScheduleGate()

        @Volatile private var planAudioBookId = ListenReadConfig.NO_AUDIOBOOK_ID
        @Volatile private var planChapterIndex = -1
        @Volatile private var planPositionMs = -1L

        internal fun beginSession(audioBookId: Long) {
            READER_SESSION.set(audioBookId)
        }

        internal fun endSession(audioBookId: Long): Boolean =
            READER_SESSION.compareAndSet(audioBookId, ListenReadConfig.NO_AUDIOBOOK_ID)

        fun readerSessionCovers(audioBookId: Long): Boolean =
            READER_SESSION.get() == audioBookId

        internal fun beginPlaybackSession(audioBookId: Long) {
            PLAYBACK_SESSION.set(audioBookId)
        }

        internal fun endPlaybackSession(audioBookId: Long): Boolean =
            PLAYBACK_SESSION.compareAndSet(audioBookId, ListenReadConfig.NO_AUDIOBOOK_ID)

        fun playbackCovers(audioBookId: Long): Boolean =
            PLAYBACK_SESSION.get() == audioBookId

        internal fun notePlaybackChapter(audioBookId: Long, chapterIndex: Int) {
            if (chapterIndex >= 0) PLAYBACK_CHAPTER.set(PlaybackChapter(audioBookId, chapterIndex))
        }

        internal fun playbackChapter(audioBookId: Long): Int? =
            PLAYBACK_CHAPTER.get()?.takeIf { it.audioBookId == audioBookId }?.chapterIndex

        /** Transcription may run while the reader is open or its audiobook plays. */
        fun sessionCovers(audioBookId: Long): Boolean =
            readerSessionCovers(audioBookId) || playbackCovers(audioBookId)

        /**
         * True when the already-scheduled worker covers this request: same book and
         * chapter within its planned backlog, or the same chapter near its planned
         * position. Chapter transitions and duplicate player/reader callbacks then
         * no longer REPLACE the running worker mid-transcription — the restart
         * (full ebook re-parse, pipeline re-init) used to leave the new chapter
         * without alignments long enough for highlighting to stop following.
         */
        internal fun isCoveredByScheduledPlan(
            audioBookId: Long,
            chapterIndex: Int,
            positionMs: Long,
        ): Boolean {
            if (audioBookId != planAudioBookId || planChapterIndex < 0) return false
            return if (chapterIndex == planChapterIndex) {
                kotlin.math.abs(positionMs - planPositionMs) <= SEEK_REPRIORITIZE_MS
            } else {
                chapterIndex in planChapterIndex..(planChapterIndex + BACKLOG_CHAPTERS)
            }
        }

        internal fun noteScheduledPlan(audioBookId: Long, chapterIndex: Int, positionMs: Long) {
            planAudioBookId = audioBookId
            planChapterIndex = chapterIndex
            planPositionMs = positionMs
        }

        /**
         * A worker that failed or was cancelled no longer covers its chapter span.
         * Identity-guarded so a replaced run cannot wipe its successor's plan.
         */
        internal fun clearScheduledPlan(audioBookId: Long, chapterIndex: Int, positionMs: Long) {
            if (planAudioBookId != audioBookId || planChapterIndex != chapterIndex || planPositionMs != positionMs) {
                return
            }
            planAudioBookId = ListenReadConfig.NO_AUDIOBOOK_ID
            planChapterIndex = -1
            planPositionMs = -1L
        }

        /**
         * Drops any recorded coverage for [audioBookId] unconditionally, e.g. after a
         * relink or unlink deleted its alignments — a covered plan would otherwise
         * suppress the reschedule that rebuilds them.
         */
        fun invalidateScheduledPlanFor(audioBookId: Long) {
            if (planAudioBookId == audioBookId) {
                planAudioBookId = ListenReadConfig.NO_AUDIOBOOK_ID
                planChapterIndex = -1
                planPositionMs = -1L
            }
        }

        private data class PlaybackChapter(val audioBookId: Long, val chapterIndex: Int)
    }
}
