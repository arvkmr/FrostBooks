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

    suspend fun scheduleIfLinked(audioBookId: Long, chapterIndex: Int, currentPositionMs: Long) {
        if (!isSupported || !hasModelDownloadConsent || dao.getLinkedEbook(audioBookId) == null) return
        schedule(audioBookId, chapterIndex, currentPositionMs)
    }

    fun schedule(audioBookId: Long, chapterIndex: Int, currentPositionMs: Long) {
        if (!isSupported || !hasModelDownloadConsent) return
        val safePositionMs = currentPositionMs.coerceAtLeast(0L)
        if (safePositionMs != currentPositionMs) {
            Log.w(TAG, "invalid schedule position corrected audiobook=$audioBookId chapter=$chapterIndex requested=$currentPositionMs")
        }
        if (!SCHEDULE_GATE.shouldEnqueue(audioBookId, chapterIndex, safePositionMs, SystemClock.elapsedRealtime())) {
            Log.d(TAG, "duplicate schedule suppressed audiobook=$audioBookId chapter=$chapterIndex positionMs=$safePositionMs")
            return
        }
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

    private companion object {
        const val TAG = "ListenRead"
        val SCHEDULE_GATE = ListenReadScheduleGate()
    }
}
