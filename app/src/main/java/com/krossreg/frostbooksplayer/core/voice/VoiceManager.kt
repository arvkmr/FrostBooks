package com.krossreg.frostbooksplayer.core.voice

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.pocket_tts_engine.CloneListener
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.example.pocket_tts_engine.PocketTtsManager
import com.krossreg.frostbooksplayer.PocketTtsAssetManager
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.cloning.AudioSegmentExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.krossreg.tts.api.TtsPreparationListener as EnginePreparationListener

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
        return if (f.isFile && f.length() > 0) f else null
    }

    /** True if the WAV for [voice] has been downloaded. */
    fun isWavDownloaded(voice: Voice): Boolean = getWavFile(voice) != null

    /** Resolves the one source WAV shared by every installed TTS engine. */
    suspend fun resolveSourceWav(
        voiceName: String,
        listener: EnginePreparationListener? = null,
    ): File? = withContext(Dispatchers.IO) {
        val baseName = VoiceSpeedVariants.baseName(voiceName)
        val catalogVoice = VoiceCatalog[baseName]
        val source = if (catalogVoice == null) {
            findCustomVoiceSource(baseName)
        } else {
            getWavFile(catalogVoice) ?: run {
                listener?.onProgress("Downloading ${catalogVoice.displayName} voice…")
                PocketTtsAssetManager(context).downloadVoiceSource(
                    catalogVoice,
                    object : PocketTtsAssetManager.ProgressListener {
                        override fun onProgress(
                            fileName: String,
                            progress: Int,
                            totalFiles: Int,
                            currentFileIndex: Int,
                        ) {
                            listener?.onProgress("Downloading $fileName ($progress%)")
                        }

                        override fun onAllCompleted() = Unit

                        override fun onError(fileName: String, e: Exception) {
                            listener?.onProgress("Could not download $fileName")
                        }
                    },
                )
            }
        }
        source?.let { ensurePcmWav(it, baseName) }
    }

    /**
     * Returns voices that have their WAV downloaded for [languageCode].
     * Falls back to voices with pre-existing safetensors (upgrade path).
     */
    fun getAvailableVoicesForLanguage(languageCode: String): List<Voice> {
        return VoiceCatalog.byLanguage(languageCode).filter { v ->
            isWavDownloaded(v) || isSafetensorsGenerated(v)
        }
    }

    /** Generates all four speed variants from a downloaded catalog voice source. */
    suspend fun generateSafetensors(
        voice: Voice,
        language: PocketTtsLanguage,
        listener: CloneListener
    ): Boolean = withContext(Dispatchers.IO) {
        val sourceFile = getWavFile(voice)?.let { ensurePcmWav(it, voice.name) }
        if (sourceFile == null) {
            Log.e(TAG, "Voice source not downloaded for ${voice.name}")
            return@withContext false
        }

        generateSafetensors(sourceFile, voice.name, language, listener)
    }

    /**
     * Resolves the requested speed file, generating a catalog or custom voice's
     * speed variants the first time one is needed. Concurrent callers share one
     * generation pass so reader startup and settings preview cannot race.
     */
    suspend fun resolveSpeedVariant(
        voiceName: String,
        speed: String,
        language: PocketTtsLanguage,
        listener: CloneListener = NO_OP_CLONE_LISTENER
    ): String? = withContext(Dispatchers.IO) {
        generationMutex.withLock {
            // Model downloads used to happen during walkthrough step three. Keep
            // the whole setup lazy and serialized now so concurrent play/preview
            // requests cannot race while writing the same model files.
            if (!ensureModelAssets(language, listener)) return@withLock null

            requestedVariant(voiceName, speed)?.let { return@withLock it }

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
                return@withLock bestExistingVariant(voiceName, speed)
            }

            Log.i(TAG, "Generating missing speed variants for $baseName")
            listener.onProgress(
                context.getString(R.string.tts_processing_voice, Voice.nameToDisplay(baseName))
            )
            generateSafetensors(wavSource, baseName, language, listener)
            bestExistingVariant(voiceName, speed)
        }
    }

    fun isSpeedVariantAvailable(voiceName: String, speed: String): Boolean =
        File(voicesDir, VoiceSpeedVariants.fileName(voiceName, speed))
            .let { it.isFile && it.length() > 0 }

    private fun requestedVariant(voiceName: String, speed: String): String? {
        val fileName = VoiceSpeedVariants.fileName(voiceName, speed)
        return fileName.takeIf {
            File(voicesDir, fileName).let { file -> file.isFile && file.length() > 0 }
        }
    }

    private fun bestExistingVariant(voiceName: String, speed: String): String? =
        VoiceSpeedVariants.fallbackFileNames(voiceName, speed).firstOrNull { fileName ->
            File(voicesDir, fileName).let { it.isFile && it.length() > 0 }
        }

    private fun findCustomVoiceSource(baseName: String): File? =
        listOf("wav", "WAV").asSequence()
            .map { extension -> File(voicesDir, "$baseName.$extension") }
            .firstOrNull { it.isFile && it.length() > 0 }

    private fun ensurePcmWav(sourceFile: File, baseName: String): File? {
        val convertedFile = File(sourceFile.parentFile, "$baseName.wav")
        if (sourceFile.extension.equals("wav", ignoreCase = true) &&
            isPcm16Mono24Khz(sourceFile)
        ) {
            return sourceFile
        }
        if (convertedFile != sourceFile && convertedFile.isFile &&
            convertedFile.length() > 0 && isPcm16Mono24Khz(convertedFile)
        ) {
            return convertedFile
        }

        // Decode into a sibling first so a malformed/unsupported WAV never
        // gets overwritten before MediaCodec has finished reading it.
        val temporaryFile = File(sourceFile.parentFile, "$baseName.normalizing.wav")
        temporaryFile.delete()

        val convertedPath = AudioSegmentExtractor.extractSegment(
            context = context,
            uri = Uri.fromFile(sourceFile),
            startSeconds = 0f,
            durationSeconds = 60f,
            outputDir = requireNotNull(sourceFile.parentFile),
            outputFileName = temporaryFile.name
        )
        val normalized = convertedPath?.let(::File)?.takeIf {
            it.isFile && it.length() > 0 && isPcm16Mono24Khz(it)
        } ?: run {
            temporaryFile.delete()
            return null
        }
        if (convertedFile.exists() && convertedFile != sourceFile) convertedFile.delete()
        if (convertedFile == sourceFile && sourceFile.exists()) sourceFile.delete()
        if (!normalized.renameTo(convertedFile)) {
            Log.e(TAG, "Could not install normalized WAV ${convertedFile.absolutePath}")
            normalized.delete()
            return null
        }
        return convertedFile
    }

    private fun isPcm16Mono24Khz(file: File): Boolean {
        return try {
        val bytes = file.inputStream().use { input ->
            val prefix = ByteArray(minOf(file.length(), 64 * 1024L).toInt())
            val count = input.read(prefix)
            if (count <= 0) ByteArray(0) else prefix.copyOf(count)
        }
        if (bytes.size < 44 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) return false
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var validFormat = false
        var hasData = false
        while (offset + 8 <= bytes.size) {
            val chunk = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = buffer.getInt(offset + 4)
            if (size < 0) return false
            val content = offset + 8
            if (content + size > bytes.size) {
                // A data chunk normally extends beyond our header prefix.
                if (chunk == "data" && size > 0) hasData = true
                break
            }
            when (chunk) {
                "fmt " -> if (size >= 16) {
                    validFormat = (buffer.getShort(content).toInt() and 0xffff) == 1 &&
                        (buffer.getShort(content + 2).toInt() and 0xffff) == 1 &&
                        buffer.getInt(content + 4) == 24_000 &&
                        (buffer.getShort(content + 14).toInt() and 0xffff) == 16
                }
                "data" -> if (size > 0) hasData = true
            }
            offset = content + size + (size and 1)
        }
        validFormat && hasData
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun generateSafetensors(
        wavFile: File,
        voiceBaseName: String,
        language: PocketTtsLanguage,
        listener: CloneListener
    ): Boolean {
        if (!ensureModelAssets(language, listener)) return false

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
        listener: CloneListener
    ): Boolean = modelDownloadMutex.withLock {
        val assets = PocketTtsAssetManager(context)
        if (assets.areModelsDownloaded(language)) return@withLock true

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
            listener.onProgress(context.getString(R.string.tts_asset_download_failed, fileName))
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
        File(voicesDir, "${voice.name}.wav").let {
            if (it.exists() && it.delete()) deleted = true
        }
        val safeName = voice.name.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        File(context.filesDir, "qwen_tts/voices/$safeName.npy").let {
            if (it.exists() && it.delete()) deleted = true
        }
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
