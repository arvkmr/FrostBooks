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
            System.loadLibrary("pocket_tts_engine")
        }
    }

    external fun initEngine(modelDir: String): Boolean
    external fun loadVoice(voicePath: String): Boolean
    external fun loadVoiceFromWav(voicePath: String): Boolean
    external fun saveVoiceAsSafetensors(voicePath: String): Boolean
    external fun synthesizeAudioChunk(text: String): ByteBuffer?
    external fun releaseEngine()

    /**
     * Boot the engine and load a voice.
     * If voiceName is null, the first `.safetensors` file found in the voices
     * directory is used. Safe to call multiple times — becomes a no-op after
     * the first successful start.
     */
    fun start(voiceName: String? = null) {
        if (isInitialized) return

        val modelsDir = File(appContext.filesDir, "pocket_tts/models")
        val voicesDir = File(appContext.filesDir, "pocket_tts/voices")

        if (!modelsDir.exists() || !voicesDir.exists()) {
            copyAssetsToInternalStorage()
        }
        voicesDir.listFiles()?.forEach { Log.d(TAG, "Voice file: ${it.name}") }

        if (!initEngine(modelsDir.absolutePath)) {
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
        Log.i(TAG, "PocketTTS Engine started with voice: $targetVoice")
    }

    private fun setupAudioTrack() {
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

    fun speak(text: String) {
        scope.launch {
            if (!isInitialized) {
                Log.w(TAG, "speak() called before start() finished")
                return@launch
            }

            val buffer = synthesizeAudioChunk(text)
            Log.d(TAG, "Synthesized audio chunk: ${buffer?.remaining()} bytes")
            if (buffer != null) {
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                audioTrack?.write(bytes, 0, bytes.size)
            }
        }
    }

    /**
     * Clone a voice from a WAV file and switch to it for synthesis.
     *
     * Behaviour:
     *   1. Find a .wav file in the voices directory (case-insensitive).
     *   2. Run the WAV through the mimi encoder + LM prefill to build an
     *      in-memory voice state.
     *   3. Persist that state as `<wav-stem>.safetensors` in the same
     *      directory so the regular loadVoice() path can pick it up on
     *      future launches.
     *   4. Speak a confirmation line using the new voice.
     *
     * Runs on a background thread because both loadVoiceFromWav and
     * synthesizeAudioChunk are blocking and should never run on the UI
     * thread.
     */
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

            speak("I've cloned your voice and saved it, this is just how it is now.")
        }
    }

    fun stop() {
        audioTrack?.pause()
        audioTrack?.flush()
    }

    fun pause() {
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