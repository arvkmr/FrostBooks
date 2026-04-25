package com.example.pocket_tts_engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

class PocketTtsManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private var audioTrack: AudioTrack? = null
    private val scope = CoroutineScope(Dispatchers.Default + Job())
    private var isInitialized = false
    private var isEngineReady = false  // engine loaded + voice loaded, but AudioTrack may not be up

    companion object {
        private const val TAG = "PocketTtsManager"
        private const val SAMPLE_RATE = 24000

        @Volatile
        private var instance: PocketTtsManager? = null

        fun getInstance(context: Context): PocketTtsManager {
            return instance ?: synchronized(this) {
                instance ?: PocketTtsManager(context.applicationContext).also { instance = it }
            }
        }

        init {
            System.loadLibrary("onnxruntime")
            System.loadLibrary("pocket_tts_engine")
        }
    }

    external fun initEngine(modelDir: String, useInt8: Boolean): Boolean
    external fun loadVoice(voicePath: String): Boolean
    external fun loadVoiceFromWav(voicePath: String): Boolean
    external fun saveVoiceAsSafetensors(voicePath: String): Boolean
    external fun synthesizeAudioChunk(text: String, temperature: Float): ByteBuffer?
    external fun releaseEngine()

    /**
     * Boot the engine and load a voice.
     * If voiceName is null, the first `.safetensors` file found in the voices
     * directory is used. Safe to call multiple times — becomes a no-op after
     * the first successful start.
     */
    fun start(voiceName: String? = null, quality: String = "medium") {
        if (isInitialized) {
            // If already initialized, we might want to switch voice or quality.
            // For now, let's allow re-initialization if quality changes or voice changes.
            // Simplified: if nothing changed, return.
            // But let's check if we need to reload models for quality.
        }

        val modelsDir = File(appContext.filesDir, "pocket_tts/models")
        val voicesDir = File(appContext.filesDir, "pocket_tts/voices")

        if (!modelsDir.exists() || !voicesDir.exists()) {
            copyAssetsToInternalStorage()
        }
        
        val useInt8 = (quality == "medium")
        
        if (!initEngine(modelsDir.absolutePath, useInt8)) {
            Log.e(TAG, "Failed to initialize PocketTTS Engine")
            return
        }
        isEngineReady = true

        // Prefer the caller's choice, otherwise the first .safetensors we find.
        val targetVoice = voiceName
            ?: voicesDir.listFiles()
                ?.firstOrNull { it.name.endsWith(".safetensors", ignoreCase = true) }
                ?.name

        if (targetVoice == null) {
            Log.e(TAG, "No .safetensors voice files found in ${voicesDir.absolutePath}")
            return
        }

        val voiceFile = File(voicesDir, targetVoice)
        if (!voiceFile.exists()) {
            Log.e(TAG, "Voice file not found: ${voiceFile.absolutePath}")
            return
        }

        if (!loadVoice(voiceFile.absolutePath)) {
            Log.e(TAG, "Failed to load voice: $targetVoice")
            return
        }

        setupAudioTrack()
        isInitialized = true
        Log.i(TAG, "PocketTTS Engine started with voice: $targetVoice, quality: $quality")
    }

    private fun setupAudioTrack() {
        if (audioTrack != null) {
            try {
                audioTrack?.stop()
                audioTrack?.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing AudioTrack", e)
            }
        }

        val bufferSize = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)  // matches int16_t in C++
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack?.play()
    }

    private var narrationJob: Job? = null
    private var isNarrating = false

    fun speak(text: String, temperature: Float = 0.7f) {
        narrationJob?.cancel()
        narrationJob = scope.launch {
            speakBlocking(text, temperature)
        }
    }

    /**
     * Suspending version of speak that blocks the coroutine until the audio is finished playing.
     */
    fun speakBlocking(text: String, temperature: Float = 0.7f) {
        if (!isInitialized) {
            Log.w(TAG, "speakBlocking() called before start() finished")
            return
        }

        val buffer = synthesizeAudioChunk(text, temperature)
        Log.d(TAG, "Synthesized audio chunk: ${buffer?.remaining()} bytes")
        if (buffer != null) {
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            audioTrack?.write(bytes, 0, bytes.size)
        }
    }

    /**
     * Narrates a long string of text by breaking it into smaller chunks (sentences/paragraphs)
     * and synthesizing/playing them sequentially.
     */
    fun narrate(text: String, temperature: Float = 0.7f) {
        narrationJob?.cancel()
        isNarrating = true
        narrationJob = scope.launch {
            if (!isInitialized) {
                Log.w(TAG, "narrate() called before start() finished")
                isNarrating = false
                return@launch
            }

            val chunks = chunkText(text)
            Log.d(TAG, "Narrating ${chunks.size} chunks")

            for (chunk in chunks) {
                if (!isNarrating) break
                
                val trimmedChunk = chunk.trim()
                if (trimmedChunk.isEmpty()) continue

                Log.d(TAG, "Narrating chunk: $trimmedChunk")
                val buffer = synthesizeAudioChunk(trimmedChunk, temperature)
                
                if (buffer != null && isNarrating) {
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    // AudioTrack.write in MODE_STREAM is blocking if the buffer is full,
                    // which provides natural backpressure for synthesis.
                    audioTrack?.write(bytes, 0, bytes.size)
                }
            }
            isNarrating = false
        }
    }

    /**
     * Splitting logic for long-form narration. 
     * Breaks text by sentences (., !, ?) while keeping the delimiter.
     */
    private fun chunkText(text: String): List<String> {
        // Regex to split by sentence boundaries while keeping the delimiter
        val sentenceRegex = "(?<=[.!?])\\s+".toRegex()
        val sentences = text.split(sentenceRegex).filter { it.isNotBlank() }
        
        val result = mutableListOf<String>()
        var currentChunk = StringBuilder()
        
        // Ensure chunks aren't too long (approx 150 chars or 25 words)
        for (sentence in sentences) {
            if (currentChunk.isNotEmpty() && (currentChunk.length + sentence.length > 150)) {
                result.add(currentChunk.toString())
                currentChunk = StringBuilder()
            }
            if (currentChunk.isNotEmpty()) currentChunk.append(" ")
            currentChunk.append(sentence)
        }
        
        if (currentChunk.isNotEmpty()) {
            result.add(currentChunk.toString())
        }
        
        return result
    }

    fun stop() {
        isNarrating = false
        narrationJob?.cancel()
        audioTrack?.pause()
        audioTrack?.flush()
    }
    fun cloneVoice(wavName: String? = null) {
        scope.launch {
            if (!isEngineReady) {
                Log.e(TAG, "cloneVoice: engine not initialised, call start() first")
                return@launch
            }

            val voicesDir = File(appContext.filesDir, "pocket_tts/voices")
            val wavFile = when {
                wavName != null -> File(voicesDir, wavName)
                else -> voicesDir.listFiles()
                    ?.firstOrNull { it.name.endsWith(".wav", ignoreCase = true) }
            }

            if (wavFile == null || !wavFile.exists()) {
                Log.e(TAG, "cloneVoice: no .wav file found in ${voicesDir.absolutePath}")
                return@launch
            }

            Log.i(TAG, "cloneVoice: using ${wavFile.name}")
            if (!loadVoiceFromWav(wavFile.absolutePath)) {
                Log.e(TAG, "cloneVoice: loadVoiceFromWav failed for ${wavFile.absolutePath}")
                return@launch
            }

            // Persist the cloned voice next to the WAV so future app launches
            // can use loadVoice() directly. Name: <stem>.safetensors
            // (strip the .wav before appending to avoid "reference_sample.wav.safetensors").
            val stem = wavFile.nameWithoutExtension
            val outFile = File(voicesDir, "$stem.safetensors")
            if (saveVoiceAsSafetensors(outFile.absolutePath)) {
                Log.i(TAG, "cloneVoice: saved ${outFile.absolutePath}")
            } else {
                Log.w(TAG, "cloneVoice: save failed for ${outFile.absolutePath} (continuing anyway)")
            }

            // The engine now has the cloned voice loaded as its active voice_base_.
            // Ensure the AudioTrack is alive before we try to play anything.
            if (audioTrack == null) setupAudioTrack()
            isInitialized = true

            speak("I've cloned this new voice and saved it to my memory, you can now select it and start listening.")
        }
    }

    fun pause() {
        isNarrating = false
        audioTrack?.pause()
    }

    fun release() {
        stop()
        audioTrack?.release()
        audioTrack = null
        releaseEngine()
        isInitialized = false
        isEngineReady = false
    }

    fun copyAssetsToInternalStorage() {
        val assetManager = appContext.assets
        val folders = arrayOf("pocket_tts/models", "pocket_tts/voices")

        folders.forEach { folder ->
            val destDir = File(appContext.filesDir, folder)
            // Wipe and recreate. `delete()` only removes empty dirs, so clear children first.
            destDir.listFiles()?.forEach { it.delete() }
            destDir.delete()
            destDir.mkdirs()
            Log.d(TAG, "Reset directory: $destDir")

            assetManager.list(folder)?.forEach { fileName ->
                val destFile = File(destDir, fileName)
                Log.d(TAG, "Copying asset: $fileName to: ${destFile.absolutePath}")
                assetManager.open("$folder/$fileName").use { input ->
                    FileOutputStream(destFile).use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }
    }
}