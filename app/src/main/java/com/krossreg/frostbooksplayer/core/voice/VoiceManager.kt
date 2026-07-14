package com.krossreg.frostbooksplayer.core.voice

import android.content.Context
import android.util.Log
import com.example.pocket_tts_engine.CloneListener
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.example.pocket_tts_engine.PocketTtsManager
import com.krossreg.frostbooksplayer.premium.PremiumEntitlementManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

class VoiceManager(private val context: Context) {

    private val voicesDir = File(context.filesDir, "pocket_tts/voices")
    private val speedVariantSuffixes = listOf("_normal", "_brisk", "_fast", "_very_fast")

    /** Returns true if at least one safetensors variant exists for this voice. */
    fun isSafetensorsGenerated(voice: Voice): Boolean {
        return getExistingSafetensors(voice).isNotEmpty()
    }

    /** Lists safetensors files that exist for [voice] (any speed variant). */
    fun getExistingSafetensors(voice: Voice): List<File> {
        val speeds = speedVariantSuffixes + ""
        return speeds.mapNotNull { suffix ->
            val f = File(voicesDir, "${voice.name}$suffix.safetensors")
            if (f.exists() && f.length() > 0) f else null
        }
    }

    /** True only when every reader speed has a non-empty generated embedding. */
    fun areAllSpeedVariantsGenerated(voice: Voice): Boolean =
        speedVariantSuffixes.all { suffix ->
            File(voicesDir, "${voice.name}$suffix.safetensors").let { it.exists() && it.length() > 0 }
        }

    /** Returns the WAV file for [voice] if it has been downloaded. */
    fun getWavFile(voice: Voice): File? {
        val langDir = File(voicesDir, voice.languageCode)
        val f = File(langDir, voice.wavFileName)
        return if (f.exists() && f.length() > 0) f else null
    }

    /** True if the WAV for [voice] has been downloaded. */
    fun isWavDownloaded(voice: Voice): Boolean = getWavFile(voice) != null

    /**
     * Returns voices that have their WAV downloaded for [languageCode].
     * Falls back to voices with pre-existing safetensors (upgrade path).
     */
    fun getAvailableVoicesForLanguage(languageCode: String): List<Voice> {
        return VoiceCatalog.byLanguage(languageCode).filter { v ->
            isWavDownloaded(v) || isSafetensorsGenerated(v)
        }
    }

    /**
     * Generates safetensors (all 4 speed variants) from the downloaded WAV.
     * The engine must be initialized with the correct language models first.
     */
    suspend fun generateSafetensors(
        voice: Voice,
        language: PocketTtsLanguage,
        listener: CloneListener
    ): Boolean = withContext(Dispatchers.IO) {
        if (voice.isPremium && !PremiumEntitlementManager.get(context).isPremium) {
            Log.w(TAG, "Premium voice generation blocked for ${voice.name}")
            return@withContext false
        }
        val tts = PocketTtsManager.getInstance(context)

        // Ensure engine is alive with the right language. If the engine hasn't
        // been started yet, boot it with any available safetensors so the ONNX
        // models are loaded; the cloning process reads from the WAV, not from
        // the currently loaded voice.
        if (!tts.isInitialized() || !tts.isEngineReady()) {
            ensureEngineReady(tts, language)
        }

        if (!tts.isEngineReady()) {
            Log.e(TAG, "Cannot clone — engine not ready for ${language.code}")
            return@withContext false
        }

        val wavFile = getWavFile(voice)
        if (wavFile == null) {
            Log.e(TAG, "WAV not downloaded for ${voice.name}")
            return@withContext false
        }

        Log.i(TAG, "Cloning ${voice.name} from ${wavFile.absolutePath}")
        tts.cloneVoiceBatch(wavFile.absolutePath, voice.name, listener)
    }

    /**
     * Boots the engine with [language] models and any available voice.
     * Blocks until the ONNX engine is ready or a timeout is reached. Loading the
     * models can take considerably longer than ten seconds on lower-end devices.
     */
    private suspend fun ensureEngineReady(
        tts: PocketTtsManager,
        language: PocketTtsLanguage
    ) {
        // Reuse any existing safetensors just to satisfy the engine start
        // requirement that a voice file exists.
        val fallbackVoice = voicesDir.listFiles()
            ?.firstOrNull { it.name.endsWith(".safetensors") && it.length() > 0 }
            ?.name

        tts.start(language, fallbackVoice)

        var timeout = 0
        while (!tts.isEngineReady() && timeout < 1_200) {
            delay(100)
            timeout++
        }
    }

    /**
     * Deletes all files for [voice] — WAV, all speed-variant safetensors,
     * and the base safetensors.
     */
    fun deleteVoice(voice: Voice): Boolean {
        var deleted = false
        // WAV
        getWavFile(voice)?.let { if (it.delete()) deleted = true }
        // All safetensors variants
        for (f in getExistingSafetensors(voice)) {
            if (f.delete()) deleted = true
        }
        // Also try the language subdirectory WAV name without extension
        val langDir = File(voicesDir, voice.languageCode)
        File(langDir, voice.wavFileName).let { if (it.exists() && it.delete()) deleted = true }
        // Try .wav extension variant if the stored one is .mp3
        val wavAlt = File(langDir, "${voice.name}.wav")
        if (wavAlt.exists() && wavAlt.delete()) deleted = true
        return deleted
    }

    companion object {
        private const val TAG = "VoiceManager"
    }
}
