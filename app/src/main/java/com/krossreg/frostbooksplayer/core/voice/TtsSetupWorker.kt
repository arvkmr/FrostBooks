package com.krossreg.frostbooksplayer.core.voice

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.pocket_tts_engine.CloneListener
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.example.pocket_tts_engine.PocketTtsManager
import com.krossreg.frostbooksplayer.PocketTtsAssetManager
import com.krossreg.frostbooksplayer.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Initializes TTS and prepares Anna's speed variants after onboarding has ended.
 * WorkManager keeps this independent from the walkthrough and MainActivity lifecycles.
 */
class TtsSetupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            val prefs = applicationContext.getSharedPreferences(
                applicationContext.getString(R.string.preferences_open_books),
                Context.MODE_PRIVATE,
            )
            val language = PocketTtsLanguage.fromCode(prefs.getString("tts_language", "en") ?: "en")
            val tts = PocketTtsManager.getInstance(applicationContext)

            withContext(Dispatchers.IO) {
                tts.copyAssetsToInternalStorage()
            }

            val voiceManager = VoiceManager(applicationContext)
            val anna = VoiceCatalog[VoiceCatalog.DEFAULT_VOICE_NAME]
            val shouldPrepareAnna = language == PocketTtsLanguage.ENGLISH &&
                anna != null &&
                PocketTtsAssetManager(applicationContext).areAssetsDownloaded(PocketTtsLanguage.ENGLISH) &&
                voiceManager.isWavDownloaded(anna) &&
                !voiceManager.areAllSpeedVariantsGenerated(anna)

            if (shouldPrepareAnna) {
                val generated = voiceManager.generateSafetensors(
                    anna,
                    PocketTtsLanguage.ENGLISH,
                    object : CloneListener {
                        override fun onProgress(message: String) = Unit
                    },
                )
                if (!generated || !voiceManager.areAllSpeedVariantsGenerated(anna)) {
                    return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
                }
                tts.switchVoice("${VoiceCatalog.DEFAULT_VOICE_NAME}${speedSuffix(prefs.getString("tts_speed", "normal"))}.safetensors")
            } else {
                val voiceName = prefs.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
                    ?: VoiceCatalog.DEFAULT_VOICE_NAME
                val speedAwareName = "$voiceName${speedSuffix(prefs.getString("tts_speed", "normal"))}.safetensors"
                val selectedVoice = speedAwareName.takeIf {
                    File(applicationContext.filesDir, "pocket_tts/voices/$it").exists()
                } ?: "$voiceName.safetensors"
                tts.start(language, selectedVoice)
            }

            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "tts-post-onboarding-setup"
        private const val MAX_RETRIES = 3

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<TtsSetupWorker>().build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }

        private fun speedSuffix(speed: String?): String = when (speed) {
            "brisk" -> "_brisk"
            "fast" -> "_fast"
            "turbo" -> "_very_fast"
            else -> "_normal"
        }
    }
}
