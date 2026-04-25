package com.example.pocket_tts_engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors

class PocketTtsManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private var audioTrack: AudioTrack? = null

    // ── Coroutine topology ──────────────────────────────────────────────────
    //
    // Synthesis and playback now run on SEPARATE dispatchers. Reason:
    //
    //   * `Dispatchers.Default` thread pool: synthesis (ONNX runs).
    //   * Single-thread dispatcher for playback: AudioTrack.write() is
    //     blocking. If both run on Dispatchers.Default and the pool gets
    //     saturated, AudioTrack.write() can park a worker thread and
    //     starve the synthesizer, producing audible gaps between
    //     sentences. Pinning playback to its own thread eliminates that
    //     possibility entirely.
    //
    // SupervisorJob means an exception in one coroutine doesn't cancel
    // its siblings — important so a failed synthesize doesn't kill an
    // in-progress playback.
    private val synthesisScope = CoroutineScope(
        Dispatchers.Default + SupervisorJob() + CoroutineName("pocket-tts-synth")
    )
    private val playbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pocket-tts-playback").apply { priority = Thread.NORM_PRIORITY + 1 }
    }
    private val playbackDispatcher = playbackExecutor.asCoroutineDispatcher()
    private val playbackScope = CoroutineScope(
        playbackDispatcher + SupervisorJob() + CoroutineName("pocket-tts-play")
    )

    private var isInitialized = false
    private var isEngineReady = false

    // The channel is replaced ONLY by narrate() at the very start of a new
    // narration session, and only after stop() has cleanly closed and
    // released the previous one. @Volatile ensures the playback consumer
    // sees the new reference without tearing.
    @Volatile
    private var synthesisChannel: Channel<ByteArray> = Channel(QUEUE_DEPTH)

    private var narrationJob: Job? = null
    private var playbackJob: Job? = null

    @Volatile private var isNarrating = false

    companion object {
        private const val TAG = "PocketTtsManager"
        private const val SAMPLE_RATE = 24000

        // Queue depth controls how many audio chunks the synthesizer is
        // allowed to be ahead of playback. With ~1.5s of audio per chunk,
        // 5 chunks = ~7.5s of buffered audio. That's far more than a chunk
        // takes to synthesize even on slow hardware, so the consumer never
        // starves. Larger values just waste memory; smaller values risk
        // gaps between chunks if synthesis hits a slow patch.
        private const val QUEUE_DEPTH = 5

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
     * directory is used.
     */
    fun start(voiceName: String? = null, quality: String = "medium") {
        if (isInitialized) return

        val modelsDir = File(appContext.filesDir, "pocket_tts/models")
        val voicesDir = File(appContext.filesDir, "pocket_tts/voices")

        //if (!modelsDir.exists() || !voicesDir.exists()) {
            copyAssetsToInternalStorage()
        //}

        val useInt8 = (quality == "medium")

        if (!initEngine(modelsDir.absolutePath, useInt8)) {
            Log.e(TAG, "Failed to initialize PocketTTS Engine")
            return
        }
        isEngineReady = true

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

        // Use a generously sized AudioTrack buffer. AudioTrack.getMinBufferSize
        // returns the *minimum* — running at minimum makes the consumer side
        // fragile to any hiccup. A 4× minimum buffer (or at least 1 second of
        // audio, whichever is larger) smooths over scheduler jitter, GC
        // pauses, and small bursts of synthesis backpressure. The trade-off is
        // start-up latency — bigger buffer means longer between AudioTrack.write()
        // and audio hitting the speaker. 4× / 1s hits a good sweet spot for
        // narration where smoothness matters more than time-to-first-sound.
        val minBufferSize = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        // bytesPerSecond = SAMPLE_RATE * 2 (16-bit mono).
        val oneSecondBytes = SAMPLE_RATE * 2
        val bufferSize = (minBufferSize * 4).coerceAtLeast(oneSecondBytes)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack?.play()
    }

    /**
     * One-shot speak. Cancels any in-progress narration and starts fresh.
     * Just delegates to narrate() for the actual pipelining.
     */
    fun speak(text: String, temperature: Float = 0.7f) {
        narrate(text, temperature)
    }

    /**
     * Suspending single-shot synthesize+write for callers who want to await
     * completion. Bypasses the narration pipeline entirely — no chunking,
     * no producer/consumer.
     */
    suspend fun speakBlocking(text: String, temperature: Float = 0.7f) {
        if (!isInitialized) {
            Log.w(TAG, "speakBlocking() called before start() finished")
            return
        }
        val buffer = synthesizeAudioChunk(text, temperature)
        if (buffer != null) {
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            audioTrack?.write(bytes, 0, bytes.size)
        }
    }

    /**
     * Narrate long text by chunking on sentence boundaries and pipelining
     * synthesis with playback.
     *
     *   sentence_chunks → [synthesisScope]        → channel → [playbackScope]   → AudioTrack
     *                      (Dispatchers.Default,              (single thread,
     *                       up to N synth threads)             pinned)
     *
     * The two scopes run on different dispatchers so AudioTrack.write()
     * blocking never parks a synthesizer worker. The channel acts as a
     * bounded buffer — synthesis stays roughly QUEUE_DEPTH chunks ahead of
     * playback, so playback never starves between sentences while still
     * giving stop() a small queue to drain.
     */
    fun narrate(text: String, temperature: Float = 0.7f) {
        // Cancel anything in flight, close the previous channel, and pause
        // AudioTrack. This must happen BEFORE we create the new channel so
        // there's no overlap between sessions.
        stop()

        if (!isInitialized) {
            Log.w(TAG, "narrate() called before start() finished")
            return
        }

        val chunks = chunkText(text)
        Log.d(TAG, "Narrating ${chunks.size} chunks")
        if (chunks.isEmpty()) return

        // Resume the AudioTrack (stop() called pause()).
        try { audioTrack?.play() } catch (_: Exception) {}

        // Fresh channel for this narration session. Captured by both jobs
        // below; the field assignment is just so external code (e.g. another
        // stop()) can find it.
        val channel = Channel<ByteArray>(QUEUE_DEPTH)
        synthesisChannel = channel
        isNarrating = true

        // Playback consumer. Iterates the channel until it's closed —
        // either naturally when synthesis finishes, or by stop()'s
        // explicit close().
        playbackJob = playbackScope.launch {
            try {
                for (audioData in channel) {
                    if (!isNarrating) break
                    audioTrack?.write(audioData, 0, audioData.size)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Playback consumer ended: ${e.message}")
            }
        }

        // Synthesis producer. send() suspends if the channel is full, which
        // is exactly the backpressure we want — synthesis runs at most
        // QUEUE_DEPTH chunks ahead of playback, no more, no less.
        narrationJob = synthesisScope.launch {
            try {
                for (chunk in chunks) {
                    if (!isNarrating || !isActive) break
                    val trimmed = chunk.trim()
                    if (trimmed.isEmpty()) continue

                    val buffer = synthesizeAudioChunk(trimmed, temperature)
                        ?: continue

                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)

                    if (!isNarrating) break
                    channel.send(bytes)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Synthesis producer ended: ${e.message}")
            } finally {
                // Signal end-of-stream so the playback consumer's for-loop
                // terminates cleanly when synthesis completes naturally.
                channel.close()
            }
        }
    }

    /**
     * Splitting logic for long-form narration.
     * Breaks text by sentences (., !, ?) keeping the delimiter, then batches
     * sentences up to ~150 chars per chunk for better LM efficiency.
     */
    private fun chunkText(text: String): List<String> {
        val sentenceRegex = "(?<=[.!?])\\s+".toRegex()
        val sentences = text.split(sentenceRegex).filter { it.isNotBlank() }

        val result = mutableListOf<String>()
        var current = StringBuilder()
        for (sentence in sentences) {
            if (current.isNotEmpty() && (current.length + sentence.length > 150)) {
                result.add(current.toString())
                current = StringBuilder()
            }
            if (current.isNotEmpty()) current.append(" ")
            current.append(sentence)
        }
        if (current.isNotEmpty()) result.add(current.toString())
        return result
    }

    /**
     * Stop the current narration session.
     *
     *   1. Flip isNarrating to false so producer/consumer see they should bail.
     *   2. Close the channel — wakes the consumer's for-loop with a clean EOF.
     *   3. Cancel both jobs (mostly a safety net after closing the channel).
     *   4. Pause and flush AudioTrack to silence any leftover buffered audio.
     */
    fun stop() {
        isNarrating = false

        try { synthesisChannel.close() } catch (_: Throwable) {}

        narrationJob?.cancel()
        playbackJob?.cancel()
        narrationJob = null
        playbackJob = null

        try {
            audioTrack?.pause()
            audioTrack?.flush()
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack pause/flush failed: ${e.message}")
        }
    }

    fun cloneVoice(wavName: String? = null) {
        synthesisScope.launch {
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

            val stem = wavFile.nameWithoutExtension
            val outFile = File(voicesDir, "$stem.safetensors")
            if (saveVoiceAsSafetensors(outFile.absolutePath)) {
                Log.i(TAG, "cloneVoice: saved ${outFile.absolutePath}")
            } else {
                Log.w(TAG, "cloneVoice: save failed for ${outFile.absolutePath}")
            }

            if (audioTrack == null) setupAudioTrack()
            isInitialized = true

            speak("I've cloned this new voice and saved it to my memory, you can now select it and start listening.")
        }
    }

    fun pause() {
        isNarrating = false
        try { audioTrack?.pause() } catch (_: Exception) {}
    }

    fun release() {
        stop()
        try { audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
        releaseEngine()
        isInitialized = false
        isEngineReady = false

        synthesisScope.cancel()
        playbackScope.cancel()
        playbackExecutor.shutdown()
    }

    fun copyAssetsToInternalStorage() {
        val assetManager = appContext.assets
        val folders = arrayOf("pocket_tts/models", "pocket_tts/voices")

        folders.forEach { folder ->
            val destDir = File(appContext.filesDir, folder)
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