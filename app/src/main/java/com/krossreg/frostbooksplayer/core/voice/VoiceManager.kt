package com.krossreg.frostbooksplayer.core.voice

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.pocket_tts_engine.CloneListener
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.example.pocket_tts_engine.PocketTtsManager
import com.krossreg.frostbooksplayer.AssetIntegrityException
import com.krossreg.frostbooksplayer.InsufficientStorageException
import com.krossreg.frostbooksplayer.PocketTtsAssetManager
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.cloning.AudioSegmentExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

class VoiceManager(private val context: Context) {

    private val voicesDir = File(context.filesDir, "pocket_tts/voices")

    // Legacy installs generated one embedding per speed; they are still found
    // (and cleaned up) so those voices keep working after the upgrade.
    private val legacySpeedSuffixes = listOf("_normal", "_brisk", "_fast", "_very_fast")

    /** Returns true if a safetensors embedding exists for this voice. */
    fun isSafetensorsGenerated(voice: Voice): Boolean {
        return getExistingSafetensors(voice).isNotEmpty()
    }

    /** Lists safetensors files that exist for [voice] (canonical or legacy). */
    fun getExistingSafetensors(voice: Voice): List<File> {
        val suffixes = legacySpeedSuffixes + ""
        return suffixes.mapNotNull { suffix ->
            val f = File(voicesDir, "${voice.name}$suffix.safetensors")
            if (f.exists() && f.length() > 0) f else null
        }
    }

    /** Returns the WAV file for [voice] if it has been downloaded. */
    fun getWavFile(voice: Voice): File? {
        val langDir = File(voicesDir, voice.languageCode)
        val f = File(langDir, voice.wavFileName)
        return if (f.isFile && f.length() > 0) f else null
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
     * Generates the voice's embedding from a downloaded catalog voice source.
     * [allowCoreModelDownload] must only be true after explicit UI confirmation.
     */
    suspend fun generateSafetensors(
        voice: Voice,
        language: PocketTtsLanguage,
        listener: CloneListener,
        allowCoreModelDownload: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        val sourceFile = getWavFile(voice)?.let { ensurePcmWav(it, voice.name) }
        if (sourceFile == null) {
            Log.e(TAG, "Voice source not downloaded for ${voice.name}")
            return@withContext false
        }

        generateSafetensors(
            sourceFile,
            voice.name,
            language,
            listener,
            allowCoreModelDownload,
        )
    }

    /**
     * Resolves the voice's embedding file, generating it the first time it is
     * needed. Concurrent callers share one generation pass so reader startup
     * and settings preview cannot race. Voice source downloads do not require
     * confirmation; the flag authorizes only a missing core model bundle.
     */
    suspend fun resolveVoiceFile(
        voiceName: String,
        language: PocketTtsLanguage,
        listener: CloneListener = NO_OP_CLONE_LISTENER,
        allowCoreModelDownload: Boolean = false,
    ): String? = withContext(Dispatchers.IO) {
        generationMutex.withLock {
            // Model downloads used to happen during walkthrough step three. Keep
            // the whole setup lazy and serialized now so concurrent play/preview
            // requests cannot race while writing the same model files.
            if (!ensureModelAssets(language, listener, allowCoreModelDownload)) {
                return@withLock null
            }

            requestedVoiceFile(voiceName)?.let {
                deleteLegacySpeedVariants(VoiceSpeedVariants.baseName(voiceName))
                return@withLock it
            }

            val baseName = VoiceSpeedVariants.baseName(voiceName)
            val catalogVoice = VoiceCatalog[baseName]

            val downloadedSource = when (catalogVoice) {
                null -> findCustomVoiceSource(baseName)
                else -> getWavFile(catalogVoice) ?: run {
                    listener.onProgress("Downloading ${catalogVoice.displayName} voice…")
                    PocketTtsAssetManager(context).downloadVoiceSource(
                        catalogVoice,
                        assetProgressListener(listener),
                    )
                }
            }
            val wavSource = downloadedSource?.let { ensurePcmWav(it, baseName) }

            if (wavSource == null) {
                Log.e(TAG, "No usable source audio for $baseName")
                return@withLock bestExistingVoiceFile(voiceName)
            }

            Log.i(TAG, "Generating voice embedding for $baseName")
            listener.onProgress(
                context.getString(R.string.tts_processing_voice, Voice.nameToDisplay(baseName))
            )
            generateSafetensors(
                wavSource,
                baseName,
                language,
                listener,
                allowCoreModelDownload,
            )
            val resolved = bestExistingVoiceFile(voiceName)
            if (resolved != null) deleteLegacySpeedVariants(baseName)
            resolved
        }
    }

    fun isVoiceFileAvailable(voiceName: String): Boolean =
        File(voicesDir, VoiceSpeedVariants.fileName(voiceName))
            .let { it.isFile && it.length() > 0 }

    /** Removes speed-baked embeddings left behind by pre-runtime-speed installs. */
    private fun deleteLegacySpeedVariants(baseName: String) {
        listOf("_brisk", "_fast", "_very_fast").forEach { suffix ->
            File(voicesDir, "$baseName$suffix.safetensors").takeIf { it.isFile }?.delete()
        }
    }

    private fun requestedVoiceFile(voiceName: String): String? {
        val fileName = VoiceSpeedVariants.fileName(voiceName)
        return fileName.takeIf {
            File(voicesDir, fileName).let { file -> file.isFile && file.length() > 0 }
        }
    }

    private fun bestExistingVoiceFile(voiceName: String): String? =
        VoiceSpeedVariants.fallbackFileNames(voiceName).firstOrNull { fileName ->
            File(voicesDir, fileName).let { it.isFile && it.length() > 0 }
        }

    private fun findCustomVoiceSource(baseName: String): File? =
        listOf("wav", "WAV").asSequence()
            .map { extension -> File(voicesDir, "$baseName.$extension") }
            .firstOrNull { it.isFile && it.length() > 0 }

    private fun ensurePcmWav(sourceFile: File, baseName: String): File? {
        if (sourceFile.extension.equals("wav", ignoreCase = true)) return sourceFile

        val convertedFile = File(sourceFile.parentFile, "$baseName.wav")
        if (convertedFile.isFile && convertedFile.length() > 0) return convertedFile

        val convertedPath = AudioSegmentExtractor.extractSegment(
            context = context,
            uri = Uri.fromFile(sourceFile),
            startSeconds = 0f,
            durationSeconds = 60f,
            outputDir = requireNotNull(sourceFile.parentFile),
            outputFileName = convertedFile.name
        )
        return convertedPath?.let(::File)?.takeIf { it.isFile && it.length() > 0 }
    }

    private suspend fun generateSafetensors(
        wavFile: File,
        voiceBaseName: String,
        language: PocketTtsLanguage,
        listener: CloneListener,
        allowCoreModelDownload: Boolean,
    ): Boolean {
        if (!ensureModelAssets(language, listener, allowCoreModelDownload)) return false

        val tts = PocketTtsManager.getInstance(context)

        // Ensure engine is alive with the right language. If the engine hasn't
        // been started yet, boot it with any available safetensors so the ONNX
        // models are loaded; the cloning process reads from the WAV, not from
        // the currently loaded voice.
        if (!tts.isEngineReadyFor(language)) {
            ensureEngineReady(tts, language)
        }

        if (!tts.isEngineReadyFor(language)) {
            Log.e(TAG, "Cannot clone — engine not ready for ${language.code}")
            return false
        }

        Log.i(TAG, "Cloning $voiceBaseName from ${wavFile.absolutePath}")
        return tts.cloneVoiceBatch(wavFile.absolutePath, voiceBaseName, listener)
    }

    private suspend fun ensureModelAssets(
        language: PocketTtsLanguage,
        listener: CloneListener,
        allowCoreModelDownload: Boolean,
    ): Boolean = modelDownloadMutex.withLock {
        val assets = PocketTtsAssetManager(context)
        if (assets.areModelsDownloaded(language)) return@withLock true
        if (!allowCoreModelDownload) {
            Log.w(TAG, "Core model download was not authorized for ${language.code}")
            return@withLock false
        }

        listener.onProgress(
            "Downloading ${language.name.lowercase().replaceFirstChar { it.uppercase() }} narration model…"
        )
        assets.downloadAssets(language, assetProgressListener(listener))

        assets.areModelsDownloaded(language).also { ready ->
            if (!ready) Log.e(TAG, "Model download incomplete for ${language.code}")
        }
    }

    private fun assetProgressListener(
        listener: CloneListener
    ): PocketTtsAssetManager.ProgressListener = object : PocketTtsAssetManager.ProgressListener {
        override fun onProgress(
            fileName: String,
            progress: Int,
            totalFiles: Int,
            currentFileIndex: Int,
        ) {
            if (listener is TtsPreparationListener) {
                listener.onAssetProgress(fileName, progress, totalFiles, currentFileIndex)
            } else {
                listener.onProgress("Downloading $fileName ($progress%)")
            }
        }

        override fun onAllCompleted() = Unit

        override fun onError(fileName: String, e: Exception) {
            // Storage and integrity failures are actionable in different ways, so say which it
            // was rather than reporting every cause as a generic download failure.
            val message = when (e) {
                is InsufficientStorageException ->
                    context.getString(R.string.tts_asset_storage_failed, fileName)
                is AssetIntegrityException ->
                    context.getString(R.string.tts_asset_integrity_failed, fileName)
                else -> context.getString(R.string.tts_asset_download_failed, fileName)
            }
            listener.onProgress(message)
        }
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

        if (tts.isEngineReady() && !tts.isEngineReadyFor(language)) {
            tts.restart(language, fallbackVoice)
        } else {
            tts.start(language, fallbackVoice)
        }

        var timeout = 0
        while (!tts.isEngineReadyFor(language) && timeout < 1_200) {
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
        private val generationMutex = Mutex()
        private val modelDownloadMutex = Mutex()
        private val NO_OP_CLONE_LISTENER = object : CloneListener {
            override fun onProgress(message: String) = Unit
        }
    }
}
