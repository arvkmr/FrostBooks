package com.example.pocket_tts_engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors

interface PocketTtsListener {
    fun onSentenceStarted(text: String)
    fun onNarrationComplete() {}
}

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

    private val trackingExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pocket-tts-tracking").apply { priority = Thread.NORM_PRIORITY }
    }
    private val trackingDispatcher = trackingExecutor.asCoroutineDispatcher()
    private val trackingScope = CoroutineScope(
        trackingDispatcher + SupervisorJob() + CoroutineName("pocket-tts-tracking")
    )

    private var listener: PocketTtsListener? = null

    fun setListener(listener: PocketTtsListener?) {
        this.listener = listener
    }

    private var isInitialized = false
    private var isEngineReady = false
    private var isHighPerformanceMode = false

    // The channel is replaced ONLY by narrate() at the very start of a new
    // narration session, and only after stop() has cleanly closed and
    // released the previous one. @Volatile ensures the playback consumer
    // sees the new reference without tearing.
    @Volatile
    private var synthesisChannel: Channel<Triple<String, ByteArray, Int>> = Channel(QUEUE_DEPTH)

    private var totalBytesWritten = 0L
    private val sentenceMetadataQueue = java.util.concurrent.ConcurrentLinkedQueue<SentenceMetadata>()
    private var trackingJob: Job? = null
    private val activeProducers = AtomicInteger(0)

    data class SentenceMetadata(val text: String, val startFrame: Long, val endFrame: Long, val originalIndex: Int = -1)

    private var playbackJob: Job? = null

    @Volatile private var isNarrating = false
    @Volatile private var currentTemperature: Float = 0.7f
    @Volatile private var currentLsdSteps: Int = 1

    companion object {
        private const val TAG = "PocketTtsManager"
        private const val SAMPLE_RATE = 24000

        // Queue depth controls how many audio chunks the synthesizer is
        // allowed to be ahead of playback. With ~1.5s of audio per chunk,
        // 10 chunks = ~15s of buffered audio.
        private const val QUEUE_DEPTH = 10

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

    external fun initEngine(modelDir: String, useInt8: Boolean, providers: Array<String>): Boolean
    external fun loadVoice(voicePath: String): Boolean
    external fun loadVoiceFromWav(voicePath: String): Boolean
    external fun saveVoiceAsSafetensors(voicePath: String): Boolean
    external fun synthesizeAudioChunk(text: String, temperature: Float, lsdSteps: Int): ByteBuffer?
    external fun releaseEngine()

    /**
     * Boot the engine and load a voice.
     * If voiceName is null, the first `.safetensors` file found in the voices
     * directory is used.
     *
     * @param providersOverride  Force a specific EP priority list, e.g.
     *                           arrayOf("xnnpack") for benchmarking. When null,
     *                           the best providers for this device are auto-
     *                           detected via [detectBestProviders].
     */
    fun start(
        language: PocketTtsLanguage = PocketTtsLanguage.ENGLISH,
        voiceName: String? = null,
        quality: String = "medium",
        providersOverride: Array<String>? = null
    ) {
        if (isInitialized) {
            return
        }

        val modelsDir = File(appContext.filesDir, "pocket_tts/models/${language.modelPath}")
        val voicesDir = File(appContext.filesDir, "pocket_tts/voices")

        // If files are missing in internal storage, check assets first
        if (!modelsDir.exists() || !voicesDir.exists() || (modelsDir.list()?.isEmpty() == true)) {
            copyAssetsToInternalStorage()
        }

        synthesisScope.launch {
            if (shouldEnterHighPerformanceMode(language)) {
                Log.i(TAG, "RTF check failed (>0.9). Entering high performance mode: XNNPACK disabled, max threads.")
                isHighPerformanceMode = true
            }
            
            withContext(Dispatchers.Main) {
                initializeEngine(language, voiceName, quality, providersOverride)
            }
        }
    }

    private fun initializeEngine(
        language: PocketTtsLanguage,
        voiceName: String?,
        quality: String,
        providersOverride: Array<String>?
    ) {
        val modelsDir = File(appContext.filesDir, "pocket_tts/models/${language.modelPath}")
        val voicesDir = File(appContext.filesDir, "pocket_tts/voices")

        val useInt8 = (quality == "medium")
        val providers = providersOverride ?: detectBestProviders()
        Log.i(TAG, "Execution providers: ${providers.joinToString(", ")}")

        if (!initEngine(modelsDir.absolutePath, useInt8, providers)) {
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

    private suspend fun shouldEnterHighPerformanceMode(language: PocketTtsLanguage): Boolean = withContext(Dispatchers.Default) {
        val modelsDir = File(appContext.filesDir, "pocket_tts/models/${language.modelPath}")
        // Temporary init for benchmark
        val benchmarkProviders = arrayOf("xnnpack")
        if (!initEngine(modelsDir.absolutePath, true, benchmarkProviders)) return@withContext false
        
        val voicesDir = File(appContext.filesDir, "pocket_tts/voices")
        val targetVoice = voicesDir.listFiles()
            ?.firstOrNull { it.name.endsWith(".safetensors", ignoreCase = true) }
        
        if (targetVoice == null || !loadVoice(targetVoice.absolutePath)) {
            releaseEngine()
            return@withContext false
        }

        val testText = "Benchmark."
        // Warmup
        repeat(2) { synthesizeAudioChunk(testText, 0.7f, 1) }

        val startTime = System.nanoTime()
        val buffer = synthesizeAudioChunk(testText, 0.7f, 1)
        val endTime = System.nanoTime()
        
        releaseEngine()
        
        if (buffer == null) return@withContext false
        
        val synthesisMs = (endTime - startTime) / 1_000_000
        val audioMs = (buffer.remaining() / 2) * 1000L / SAMPLE_RATE
        val rtf = if (audioMs > 0) synthesisMs.toDouble() / audioMs else 1.0
        
        Log.i(TAG, "Startup RTF check: $rtf (synth: ${synthesisMs}ms, audio: ${audioMs}ms)")
        rtf >= 1.0
    }

    fun restart(
        language: PocketTtsLanguage = PocketTtsLanguage.ENGLISH,
        voiceName: String? = null,
        quality: String = "medium",
        providersOverride: Array<String>? = null
    ) {
        stop()
        isInitialized = false
        isEngineReady = false
        start(language, voiceName, quality, providersOverride)
    }

    /**
     * Update TTS parameters for an ongoing narration.
     */
    fun updateParameters(temperature: Float, lsdSteps: Int) {
        currentTemperature = temperature
        currentLsdSteps = lsdSteps
        Log.d(TAG, "Updated TTS parameters: temp=$temperature, lsdSteps=$lsdSteps")
    }

    // ── Execution provider selection ────────────────────────────────────────
    //
    // Relies on the custom ORT build (libs/onnxruntime-release.aar) which
    // includes QNN, NNAPI, and XNNPACK. If you ever switch back to a Maven
    // AAR, revisit this — the standard `onnxruntime-android-qnn` is QNN-only
    // and the standard `onnxruntime-android` lacks QNN.
    //
    // Default policy:
    //   * Snapdragon SoC          →  ["qnn", "xnnpack"]
    //   * Other SoC + Android 10+ →  ["nnapi", "xnnpack"]
    //   * Older / fallback        →  ["xnnpack"]
    //
    // XNNPACK is always last as a CPU accelerator. ORT applies EPs in order
    // and falls through per-op, so listing QNN first means "use the NPU
    // where you can, accelerated CPU otherwise."
    //
    // Note on QNN HTP + dynamic shapes: lm_main has dynamic state shapes and
    // QNN HTP refuses to compile those. The C++ side wraps each session's
    // EP application in try/catch and ORT falls back per-op to XNNPACK/CPU
    // for that session. So you'll see QNN accelerate encoder/decoder/
    // conditioner/lm_flow but lm_main staying on XNNPACK — expected.
    //
    // Note on QNN HTP + FP32 models: HTP only supports quantized models. If
    // useInt8=false (high-quality mode), QNN nodes won't compile and ORT
    // falls through to XNNPACK. That's why XNNPACK matters even on
    // Snapdragon — it's the FP32 path's fast lane.
    private fun detectBestProviders(): Array<String> {
        val sdk = Build.VERSION.SDK_INT
        val socMfr   = if (sdk >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else "<API<31>"
        val socModel = if (sdk >= Build.VERSION_CODES.S) Build.SOC_MODEL        else "<API<31>"
        Log.i(TAG, "SoC: manufacturer=$socMfr model=$socModel " +
                "hardware=${Build.HARDWARE} board=${Build.BOARD}")

        val isSnapdragon = isSnapdragonSoc()

        if (isHighPerformanceMode) {
            return emptyArray() // Fallback to plain CPU with max threads (handled in C++)
        }

        return when {
            isSnapdragon -> arrayOf( "xnnpack")
            else         -> arrayOf("xnnpack")
        }
    }

    private fun isSnapdragonSoc(): Boolean {
        // Build.SOC_MANUFACTURER is the canonical signal but only exists on
        // API 31+. Fall back to HARDWARE/BOARD strings which leak the SoC
        // family on virtually every Snapdragon device shipped since 2015.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val mfr = Build.SOC_MANUFACTURER.lowercase()
            if (mfr.contains("qti") || mfr.contains("qualcomm")) return true
        }
        val hw = (Build.HARDWARE ?: "").lowercase()
        val board = (Build.BOARD ?: "").lowercase()
        return hw.contains("qcom") ||
                hw.startsWith("sm")  ||  // sm8550, sm8650, sm7250 ...
                hw.startsWith("sdm") ||  // sdm845, sdm855 ...
                hw.startsWith("msm") ||
                board.contains("msm")
    }

    // hasQnnLibraries() removed: File.exists() doesn't work against APKs
    // built with extractNativeLibs="false" (the default since AGP 3.6) —
    // native libs stay packed inside the APK and are dlopen'd directly.
    // SoC detection is sufficient; the C++ try/catch on
    // AppendExecutionProvider("QNN", ...) is the runtime safety net.

    private fun setupAudioTrack() {
        if (audioTrack != null) {
            try {
                audioTrack?.stop()
                audioTrack?.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing AudioTrack", e)
            }
        }

        // Buffer size for AudioTrack. We want this to be small enough to be 
        // responsive to stop/flush, but large enough to prevent underruns.
        // 1.5 seconds is a good middle ground.
        val bytesPerSecond = SAMPLE_RATE * 2
        val bufferSizeSeconds = 1.5
        val bufferSizeInBytes = (bytesPerSecond * bufferSizeSeconds).toInt()

        val minBufferSize = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = bufferSizeInBytes.coerceAtLeast(minBufferSize)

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
    fun speak(text: String, temperature: Float = 0.7f, lsdSteps: Int = 1) {
        narrate(text, temperature, lsdSteps)
    }

    /**
     * Suspending single-shot synthesize+write for callers who want to await
     * completion. Bypasses the narration pipeline entirely — no chunking,
     * no producer/consumer.
     */
    suspend fun speakBlocking(text: String, temperature: Float = 0.7f, lsdSteps: Int = 1) {
        if (!isInitialized) {
            Log.w(TAG, "speakBlocking() called before start() finished")
            return
        }
        val buffer = synthesizeAudioChunk(text, temperature, lsdSteps)
        if (buffer != null) {
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            audioTrack?.write(bytes, 0, bytes.size)
        }
    }

    /**
     * Narrate long text by chunking on sentence boundaries and pipelining
     * synthesis with playback.
     */
    fun narrate(text: String, temperature: Float = 0.7f, lsdSteps: Int = 1) {
        // Cancel anything in flight and reset
        stop()

        if (!isInitialized) {
            Log.w(TAG, "narrate() called before start() finished")
            return
        }

        isNarrating = true
        activeProducers.set(0)
        synthesisChannel = Channel(QUEUE_DEPTH)

        startPlaybackJobs()
        enqueue(text, temperature, lsdSteps, 0)
    }

    /**
     * Enqueue more text to the current narration session without stopping.
     * This allows for seamless transitions between chapters/paragraphs.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun enqueue(text: String, temperature: Float = 0.7f, lsdSteps: Int = 1, startIndex: Int = 0) {
        if (!isInitialized) return

        currentTemperature = temperature
        currentLsdSteps = lsdSteps

        if (!isNarrating || synthesisChannel.isClosedForSend) {
            narrate(text, temperature, lsdSteps)
            return
        }

        val chunks = chunkText(text)
        Log.d(TAG, "Enqueuing ${chunks.size} chunks starting at index $startIndex")

        activeProducers.incrementAndGet()
        synthesisScope.launch {
            try {
                chunks.forEachIndexed { index, chunk ->
                    if (!isNarrating || !isActive) return@forEachIndexed
                    val trimmed = chunk.trim()
                    if (trimmed.isEmpty()) return@forEachIndexed

                    val buffer = try {
                        synthesizeAudioChunk(trimmed, currentTemperature, currentLsdSteps)
                    } catch (e: Exception) {
                        Log.e(TAG, "Synthesis failed for chunk: $trimmed", e)
                        null
                    } ?: return@forEachIndexed

                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)

                    if (!isNarrating) return@forEachIndexed
                    try {
                        synthesisChannel.send(Triple(trimmed, bytes, startIndex + index))
                    } catch (e: Exception) {
                        Log.w(TAG, "Channel send failed: ${e.message}")
                        return@forEachIndexed
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Synthesis producer ended: ${e.message}")
            } finally {
                if (activeProducers.decrementAndGet() == 0 && isNarrating) {
                    try { synthesisChannel.close() } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun startPlaybackJobs() {
        // Playback consumer
        playbackJob = playbackScope.launch {
            try {
                for ((sentence, audioData, originalIndex) in synthesisChannel) {
                    if (!isNarrating) break

                    val startFrame = totalBytesWritten / 2
                    val numFrames = audioData.size / 2
                    val endFrame = startFrame + numFrames

                    sentenceMetadataQueue.add(SentenceMetadata(sentence, startFrame, endFrame, originalIndex))

                    try {
                        if (audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            audioTrack?.play()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to start AudioTrack", e)
                    }

                    audioTrack?.write(audioData, 0, audioData.size)
                    totalBytesWritten += audioData.size
                }
                // Channel drained naturally — wait for hardware buffer to empty then notify
                if (isNarrating) {
                    val bytesQueued = totalBytesWritten
                    while (isNarrating) {
                        val head = audioTrack?.playbackHeadPosition?.toLong() ?: 0L
                        if (head * 2 >= bytesQueued) break
                        delay(100)
                    }
                    if (isNarrating) {
                        isNarrating = false
                        withContext(Dispatchers.Main) { listener?.onNarrationComplete() }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Playback consumer ended: ${e.message}")
            }
        }

        // Monitoring job to sync UI with ACTUAL hardware playback.
        // Must run on a DIFFERENT thread from playbackJob, because audioTrack.write()
        // is a blocking call that pins the playbackDispatcher thread. If trackingJob
        // shared that thread, onSentenceStarted would only fire between write() calls
        // (i.e., between chunks) instead of at the actual playback position.
        trackingJob = trackingScope.launch {
            var lastStartedIndex = -1
            while (isActive && isNarrating) {
                val head = try {
                    audioTrack?.playbackHeadPosition?.toLong() ?: 0L
                } catch (e: Exception) { 0L }

                // Remove sentences that are fully finished playing
                while (sentenceMetadataQueue.isNotEmpty() && (sentenceMetadataQueue.peek()?.endFrame ?: Long.MAX_VALUE) <= head) {
                    sentenceMetadataQueue.poll()
                }

                val current = sentenceMetadataQueue.peek()
                if (current != null && head >= current.startFrame) {
                    if (current.originalIndex > lastStartedIndex) {
                        listener?.onSentenceStarted(current.text)
                        lastStartedIndex = current.originalIndex
                    }
                }

                delay(50) // High frequency for tight sync
            }
        }
    }

    /**
     * Splitting logic for long-form narration.
     * Breaks text by sentences (., !, ?, :, ;) keeping the delimiter.
     * 1:1 mapping between chunks and sentences ensures perfect UI synchronization.
     *
     * Optimization: If a chunk has fewer than 5 words, it's merged with the next one
     * to ensure stable TTS prosody and reduce synthesis overhead.
     */
    private fun chunkText(text: String): List<String> {
        val sentenceRegex = "(?<=[.!?\\u3002\\uff01\\uff1f;:])\\s+".toRegex()
        val rawChunks = text.split(sentenceRegex).filter { it.isNotBlank() }

        if (rawChunks.isEmpty()) return emptyList()

        val stableChunks = mutableListOf<String>()
        var currentBuffer = ""

        rawChunks.forEach { chunk ->
            if (currentBuffer.isEmpty()) {
                currentBuffer = chunk
            } else {
                currentBuffer += " $chunk"
            }

            // Check word count of the current accumulated buffer
            val wordCount = currentBuffer.trim().split("\\s+".toRegex()).size
            if (wordCount >= 5) {
                stableChunks.add(currentBuffer)
                currentBuffer = ""
            }
        }
        
        // Add remaining buffer if any
        if (currentBuffer.isNotEmpty()) {
            if (stableChunks.isNotEmpty()) {
                // Append to last chunk if it's very short
                val lastIdx = stableChunks.size - 1
                stableChunks[lastIdx] = stableChunks[lastIdx] + " " + currentBuffer
            } else {
                stableChunks.add(currentBuffer)
            }
        }

        return stableChunks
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
        activeProducers.set(0)

        try { synthesisChannel.close() } catch (_: Throwable) {}

        playbackJob?.cancel()
        trackingJob?.cancel()
        playbackJob = null
        trackingJob = null

        sentenceMetadataQueue.clear()
        totalBytesWritten = 0

        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop() // Reset head position to 0
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack stop/flush failed: ${e.message}")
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
        trackingScope.cancel()
        playbackExecutor.shutdown()
        trackingExecutor.shutdown()
    }

    fun copyAssetsToInternalStorage() {
        val assetManager = appContext.assets
        val folders = arrayOf("pocket_tts/models", "pocket_tts/voices")

        folders.forEach { folder ->
            val destDir = File(appContext.filesDir, folder)
            if (!destDir.exists()) destDir.mkdirs()

            assetManager.list(folder)?.forEach { fileName ->
                val destFile = File(destDir, fileName)
                if (!destFile.exists()) {
                    Log.d(TAG, "Copying asset: $fileName to: ${destFile.absolutePath}")
                    try {
                        assetManager.open("$folder/$fileName").use { input ->
                            FileOutputStream(destFile).use { output ->
                                input.copyTo(output)
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to copy asset $fileName", e)
                    }
                }
            }
        }
    }
}