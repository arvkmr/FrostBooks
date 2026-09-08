package com.example.pocket_tts_engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors

interface PocketTtsListener {
    fun onSentenceStarted(text: String, originalText: String = text)
    fun onNarrationComplete() {}
    fun onPlaybackStateChanged(isPlaying: Boolean) {}
}

interface CloneListener {
    fun onProgress(message: String)
}

interface PocketTtsStreamSink {
    /** Return false to abort native synthesis (e.g. stop() was called). */
    fun onChunk(pcm: ByteArray): Boolean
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
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<PocketTtsListener>()

    fun setListener(listener: PocketTtsListener?) {
        this.listener = listener
    }

    fun addListener(listener: PocketTtsListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: PocketTtsListener) {
        listeners.remove(listener)
    }

    private fun notifySentenceStarted(text: String, originalText: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            listener?.onSentenceStarted(text, originalText)
            listeners.forEach { it.onSentenceStarted(text, originalText) }
        }
    }

    private fun notifyNarrationComplete() {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            listener?.onNarrationComplete()
            listeners.forEach { it.onNarrationComplete() }
        }
    }

    private fun notifyPlaybackStateChanged(isPlaying: Boolean) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            listener?.onPlaybackStateChanged(isPlaying)
            listeners.forEach { it.onPlaybackStateChanged(isPlaying) }
        }
    }

    fun fireSentenceStarted(text: String, originalText: String = text) {
        notifySentenceStarted(text, originalText)
    }

    fun fireNarrationComplete() {
        notifyNarrationComplete()
    }

    @Volatile private var isInitialized = false
    @Volatile private var isEngineReady = false
    @Volatile private var isStarting = false
    @Volatile private var engineLanguage: PocketTtsLanguage? = null

    fun isInitialized(): Boolean = isInitialized
    fun isEngineReady(): Boolean = isEngineReady
    fun isEngineReadyFor(language: PocketTtsLanguage): Boolean =
        isEngineReady && engineLanguage == language

    private val synthesisGeneration = AtomicInteger(0)

    @Volatile private var totalBytesWritten = 0L
    private val sentenceMetadataQueue = java.util.concurrent.ConcurrentLinkedQueue<SentenceMetadata>()

    // Reused across polls to avoid per-tick allocation.
    private val audioTimestamp = AudioTimestamp()

    /**
     * The frame actually being rendered at the speaker right now.
     *
     * [AudioTrack.getPlaybackHeadPosition] counts frames the mixer has consumed
     * from the track buffer, which runs AHEAD of acoustic output by the
     * device's output-pipeline latency (DSP buffering, and especially large on
     * Bluetooth/cast). Driving the highlight off it makes the highlight lead
     * the audio by several short sentences. [AudioTrack.getTimestamp] reports
     * the frame presented at the output at a known time; we interpolate from
     * there to "now" for an accurate, latency-compensated position. Both use
     * the same per-track frame clock (zeroed on flush), so callers can subtract
     * the narration baseline either way. Falls back to the head position when a
     * timestamp isn't available yet (e.g. just after start, or unsupported).
     */
    private fun presentedFrame(track: AudioTrack): Long {
        return try {
            if (track.getTimestamp(audioTimestamp)) {
                val elapsedNs = (System.nanoTime() - audioTimestamp.nanoTime).coerceAtLeast(0L)
                // With a playback speed set, the head advances proportionally
                // faster; scale the interpolation to stay in source-frame units.
                audioTimestamp.framePosition +
                    (elapsedNs * SAMPLE_RATE / 1_000_000_000L) * playbackSpeed.toLong()
            } else {
                track.playbackHeadPosition.toLong()
            }
        } catch (e: Exception) {
            track.playbackHeadPosition.toLong()
        }
    }
    private var trackingJob: Job? = null
    private val activeProducers = AtomicInteger(0)
    private val activeSynthesisJobs = java.util.Collections.synchronizedSet(mutableSetOf<Job>())

    class SentenceMetadata(
    val text: String,
    val originalText: String,
    val startFrame: Long,
    @Volatile var endFrame: Long
    ) {
        @Volatile var isStartedNotified: Boolean = false
    }

    /**
     * Single PCM segment in the synthesis -> playback channel. A sentence may
     * be split across multiple segments now; only the FIRST segment of a
     * sentence carries the (processed, original) text. Continuation segments
     * have both nulls.
     */
    private data class AudioSegment(
        val pcm: ByteArray,
        val processed: String? = null,
        val original: String? = null
    )

    private var playbackJob: Job? = null

    @Volatile private var isNarrating = false
    @Volatile private var isPaused = false
    /** Keeps the playback consumer alive while the reader loads another chapter. */
    @Volatile private var keepChannelOpen = false
    @Volatile private var currentTemperature: Float = 0.7f
    @Volatile private var currentLsdSteps: Int = 1
    @Volatile private var playbackSpeed: Float = 1f

    private val synthesisMutex = Mutex()
    private val enqueueMutex = Mutex()

    companion object {
        private const val TAG = "PocketTtsManager"
        const val PCM_SAMPLE_RATE_HZ = 24_000
        const val PCM_CHANNEL_COUNT = 1
        const val PCM_BYTES_PER_SAMPLE = 2
        const val PCM_BYTES_PER_MILLISECOND =
            PCM_SAMPLE_RATE_HZ * PCM_CHANNEL_COUNT * PCM_BYTES_PER_SAMPLE / 1_000
        private const val SAMPLE_RATE = PCM_SAMPLE_RATE_HZ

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


    // Streaming variant of synthesizeAudioChunk. PCM is delivered via the sink
// after every 15 decoded latent frames (~1.2 s) plus a final trailing chunk.
    external fun synthesizeStreaming(
        text: String, temperature: Float, lsdSteps: Int, sink: PocketTtsStreamSink
    ): Boolean


    @Volatile
    private var synthesisChannel: Channel<AudioSegment> = Channel(QUEUE_DEPTH)
    external fun initEngine(modelDir: String, useInt8: Boolean, providers: Array<String>): Boolean
    external fun loadVoice(voicePath: String): Boolean
    external fun loadVoiceFromWav(voicePath: String): Boolean
    external fun saveVoiceAsSafetensors(voicePath: String): Boolean
    external fun synthesizeAudioChunk(text: String, temperature: Float, lsdSteps: Int): ByteArray?
    external fun nativeCloneVoiceBatch(wavPath: String, voicesDir: String, voiceBaseName: String, listener: CloneListener): Boolean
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
        providersOverride: Array<String>? = null
    ) {
        synchronized(this) {
            if (isInitialized || isStarting) return
            isStarting = true
        }

        val modelsDir = File(appContext.filesDir, "pocket_tts/models/${language.modelPath}")
        val voicesDir = File(appContext.filesDir, "pocket_tts/voices")

        // If files are missing in internal storage, check assets first
        if (!modelsDir.exists() || !voicesDir.exists() || (modelsDir.list()?.isEmpty() == true)) {
            copyAssetsToInternalStorage()
        }

        synthesisScope.launch {
            try {
                initializeEngine(language, voiceName, providersOverride)
            } finally {
                isStarting = false
            }
        }
    }

    private suspend fun initializeEngine(
        language: PocketTtsLanguage,
        voiceName: String?,
        providersOverride: Array<String>?
    ) = enqueueMutex.withLock {
        synthesisMutex.withLock {
            val modelsDir = File(appContext.filesDir, "pocket_tts/models/${language.modelPath}")
            val voicesDir = File(appContext.filesDir, "pocket_tts/voices")

            val useInt8 = true
            val providers = providersOverride ?: detectBestProviders()
            Log.i(TAG, "Execution providers: ${providers.joinToString(", ")}")

            if (!initEngine(modelsDir.absolutePath, useInt8, providers)) {
                Log.e(TAG, "Failed to initialize PocketTTS Engine")
                return@withLock
            }
            isEngineReady = true
            engineLanguage = language

            val targetVoice = voiceName
                ?: voicesDir.listFiles()
                    ?.firstOrNull { it.name.endsWith(".safetensors", ignoreCase = true) }
                    ?.name

            if (targetVoice == null) {
                Log.e(TAG, "No .safetensors voice files found in ${voicesDir.absolutePath}")
                return@withLock
            }

            val voiceFile = File(voicesDir, targetVoice)
            if (!voiceFile.exists()) {
                Log.e(TAG, "Voice file not found: ${voiceFile.absolutePath}")
                return@withLock
            }

            if (!loadVoice(voiceFile.absolutePath)) {
                Log.e(TAG, "Failed to load voice: $targetVoice")
                return@withLock
            }

            setupAudioTrack()
            isInitialized = true
            Log.i(TAG, "PocketTTS Engine started with voice: $targetVoice")
        }
    }

    fun restart(
        language: PocketTtsLanguage = PocketTtsLanguage.ENGLISH,
        voiceName: String? = null,
        providersOverride: Array<String>? = null
    ) {
        stop()
        isInitialized = false
        isEngineReady = false
        isStarting = false
        engineLanguage = null
        start(language, voiceName, providersOverride)
    }

    /**
     * Update TTS parameters for an ongoing narration.
     */
    fun updateParameters(temperature: Float, lsdSteps: Int) {
        currentTemperature = temperature
        currentLsdSteps = lsdSteps
        Log.d(TAG, "Updated TTS parameters: temp=$temperature, lsdSteps=$lsdSteps")
    }

    /**
     * Sets a runtime playback speed multiplier (e.g. 0.5f–2f). Applied via
     * AudioTrack time-stretch so pitch is preserved, and remembered so tracks
     * rebuilt for later narrations keep the speed. Sentence tracking is
     * unaffected: the playback head advances proportionally to the speed while
     * remaining in source-frame units.
     */
    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.takeIf { it.isFinite() && it > 0f } ?: 1f
        if (clamped == playbackSpeed) return
        playbackSpeed = clamped
        applyPlaybackSpeed(audioTrack)
    }

    fun getPlaybackSpeed(): Float = playbackSpeed

    private fun applyPlaybackSpeed(track: AudioTrack?) {
        if (track == null) return
        try {
            track.playbackParams = PlaybackParams().allowDefaults().setSpeed(playbackSpeed)
        } catch (e: Exception) {
            // Some HALs reject time-stretch; narration continues at 1x instead.
            Log.w(TAG, "Playback speed $playbackSpeed not applied: ${e.message}")
        }
    }


    /**
     * Hot-swap the current voice while active. Subsequent synthesis will use the new voice.
     * Narrations in-flight in the AudioTrack buffer will continue with the old voice until
     * those chunks finish playing.
     */
    suspend fun switchVoice(voiceName: String) = withContext(Dispatchers.Default) {
        if (!isEngineReady) {
            Log.e(TAG, "switchVoice: engine not initialized")
            return@withContext
        }

        val voicesDir = File(appContext.filesDir, "pocket_tts/voices")
        val voiceFile = File(voicesDir, voiceName)
        if (!voiceFile.exists()) {
            Log.e(TAG, "switchVoice: voice file not found: ${voiceFile.absolutePath}")
            return@withContext
        }

        synthesisMutex.withLock {
            if (loadVoice(voiceFile.absolutePath)) {
                Log.i(TAG, "switchVoice: voice hot-swapped to $voiceName")
            } else {
                Log.e(TAG, "switchVoice: failed to load voice $voiceName")
            }
        }
    }

    private fun detectBestProviders(): Array<String> {
        return arrayOf( "xnnpack")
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

        // A fresh track is built per narration; re-apply the user's speed.
        applyPlaybackSpeed(audioTrack)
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
    suspend fun speakBlocking(
        text: String,
        temperature: Float = 0.7f,
        lsdSteps: Int = 1,
    ) = withContext(Dispatchers.Default) {
        if (!isInitialized) {
            Log.w(TAG, "speakBlocking() called before start() finished")
            return@withContext
        }

        val text1  = preprocessText(text)
        val processedText = stripUnspokenCharacters(text1)
        val bytes = synthesizeAudioChunk(processedText, temperature, lsdSteps)
        if (bytes != null) {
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
        keepChannelOpen = false
        notifyPlaybackStateChanged(true)
        activeProducers.set(0)
        synthesisGeneration.incrementAndGet()

        synthesisChannel = Channel(QUEUE_DEPTH)
        // Rebuild the AudioTrack for each fresh narration so its frame counter
        // starts cleanly at zero. startPlaybackJobs() captures a per-narration
        // baseline frame and the tracking loop reads playback position relative
        // to it; on a REUSED track, flush()/stop() zeroing that counter is
        // device-/timing-dependent, and getTimestamp() can momentarily report
        // the PREVIOUS narration's leftover frame while the baseline read ~0 (or
        // the reverse). The two then land on different clocks, the head is
        // mis-estimated, and the first sentences fire in a burst — the highlight
        // leads the audio by a few sentences (intermittently). A brand-new track
        // removes the ambiguity: baseline and every read share one zero-based
        // clock, so the highlight tracks the audio from the very first sentence.
        setupAudioTrack()
        startPlaybackJobs()
        enqueue(text, temperature, lsdSteps, 0)
    }

    /**
     * Narrate a list of pre-split sentences. Avoids re-chunking on the main thread.
     */
    fun narrate(
        sentences: List<String>,
        temperature: Float = 0.7f,
        lsdSteps: Int = 1,
        keepChannelOpen: Boolean = false
    ) {
        stop()
        if (!isInitialized) return

        isNarrating = true
        this.keepChannelOpen = keepChannelOpen
        notifyPlaybackStateChanged(true)
        activeProducers.set(0)
        synthesisGeneration.incrementAndGet()

        synthesisChannel = Channel(QUEUE_DEPTH)
        // Fresh track per narration — see the rationale in narrate(text): a
        // brand-new AudioTrack guarantees a zero-based frame counter so the
        // baseline and the getTimestamp()/playbackHeadPosition reads share one
        // clock, preventing the intermittent start-time highlight burst.
        setupAudioTrack()
        startPlaybackJobs()
        enqueue(sentences, temperature, lsdSteps)
    }

    /**
     * Synthesize one sentence with streaming output. Each emitted PCM chunk is
     * forwarded to synthesisChannel; only the first chunk of the sentence
     * carries the (processed, original) text — the rest are pure continuations
     * that the playback consumer will append to the same SentenceMetadata.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private suspend fun synthesizeAndForward(original: String, generation: Int) {
        if (!isNarrating || generation != synthesisGeneration.get()) return
        val trimmed = original.trim()
        if (trimmed.isEmpty()) return

        val text1 = preprocessText(trimmed)
        val processed = stripUnspokenCharacters(text1)

        val firstChunkPosted = java.util.concurrent.atomic.AtomicBoolean(false)
        val sink = object : PocketTtsStreamSink {
            override fun onChunk(pcm: ByteArray): Boolean {
                if (!isNarrating || generation != synthesisGeneration.get()) return false
                val seg = if (firstChunkPosted.compareAndSet(false, true)) {
                    AudioSegment(pcm, processed, original)
                } else {
                    AudioSegment(pcm)
                }
                // trySendBlocking gives us natural backpressure: when the
                // consumer is keeping up we just send and return; when the
                // channel is full we block this synthesis thread until a slot
                // opens. Closing the channel (stop()) returns Closed and we
                // bail, which tells native to abort the generation loop.
                return try {
                    val r = synthesisChannel.trySendBlocking(seg)
                    r.isSuccess && isNarrating && generation == synthesisGeneration.get()
                } catch (_: Throwable) {
                    false
                }
            }
        }

        try {
            synthesisMutex.withLock {
                if (!isNarrating || !isEngineReady ||
                    generation != synthesisGeneration.get()) return@withLock
                synthesizeStreaming(processed, currentTemperature, currentLsdSteps, sink)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Streaming synthesis failed for: $processed", e)
        }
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

        activeProducers.incrementAndGet()
        val generation = synthesisGeneration.get()
        synthesisScope.launch {
            val currentJob = coroutineContext[Job]!!
            activeSynthesisJobs.add(currentJob)
            try {
                enqueueMutex.withLock {
                    // Move chunking to background thread
                    val chunks = chunkText(text)
                    Log.d(TAG, "Enqueuing ${chunks.size} chunks starting at index $startIndex")

                    chunks.forEach { original ->
                        if (!isNarrating || !isActive || generation != synthesisGeneration.get()) return@forEach
                        synthesizeAndForward(original, generation)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Synthesis producer ended: ${e.message}")
            } finally {
                activeSynthesisJobs.remove(currentJob)
                if (activeProducers.decrementAndGet() == 0 && isNarrating && !keepChannelOpen) {
                    try {
                        synthesisChannel.close()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    /**
     * Enqueue a list of pre-split sentences.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun enqueue(
        sentences: List<String>,
        temperature: Float = 0.7f,
        lsdSteps: Int = 1,
        keepChannelOpen: Boolean = false
    ) {
        if (!isInitialized) return
        currentTemperature = temperature
        currentLsdSteps = lsdSteps

        Log.d(TAG, "enqueue called with ${sentences.size} sentences. isNarrating=$isNarrating")

        if (!isNarrating || synthesisChannel.isClosedForSend) {
            narrate(sentences, temperature, lsdSteps, keepChannelOpen)
            return
        }

        if (keepChannelOpen) this.keepChannelOpen = true

        activeProducers.incrementAndGet()
        val generation = synthesisGeneration.get()
        synthesisScope.launch {
            val currentJob = coroutineContext[Job]!!
            activeSynthesisJobs.add(currentJob)
            try {
                enqueueMutex.withLock {
                    sentences.forEach { original ->
                        if (!isNarrating || !isActive || generation != synthesisGeneration.get()) return@forEach
                        synthesizeAndForward(original, generation)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Synthesis producer ended: ${e.message}")
            } finally {
                activeSynthesisJobs.remove(currentJob)
                if (activeProducers.decrementAndGet() == 0 && isNarrating && !this@PocketTtsManager.keepChannelOpen) {
                    try {
                        synthesisChannel.close()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private fun stripUnspokenCharacters(text: String): String =
        TtsTextProcessor.stripUnspokenCharacters(text)

    private fun preprocessText(text: String): String =
        TtsTextProcessor.preprocessText(text)

    private fun chunkText(text: String): List<String> =
        TtsTextProcessor.chunkText(text)

    private fun startPlaybackJobs() {
        // Tracks the metadata for the sentence currently being streamed in, so
        // continuation chunks can extend its endFrame in place.
        var pendingMetadata: SentenceMetadata? = null

        // Per-sentence startFrame/endFrame are relative to THIS narration
        // (totalBytesWritten was reset to 0 by stop()). The AudioTrack's
        // playbackHeadPosition, however, is an absolute counter on the shared,
        // long-lived track that is NOT reliably reset to zero between
        // narrations — flush()/stop() resetting it is device- and
        // timing-dependent. When it isn't reset, the head starts at a large
        // leftover value while the new sentences start near 0, so the tracking
        // loop classifies the first sentences as "already played", fires their
        // onSentenceStarted in a burst, and the UI highlight jumps far ahead
        // and desyncs (intermittently). Capture the head once here, before any
        // new audio is written, and make all tracking math relative to it.
        val frameBaseline = audioTrack?.let { presentedFrame(it) } ?: 0L

        // Playback consumer
        playbackJob = playbackScope.launch {
            try {
                for (segment in synthesisChannel) {
                    if (!isNarrating) break

                    val startFrame = totalBytesWritten / 2
                    val numFrames = segment.pcm.size / 2L
                    val endFrame = startFrame + numFrames

                    if (segment.processed != null && segment.original != null) {
                        // First chunk of a new sentence.
                        val meta = SentenceMetadata(
                            segment.processed, segment.original, startFrame, endFrame
                        )
                        sentenceMetadataQueue.add(meta)
                        pendingMetadata = meta
                    } else {
                        // Continuation chunk — extend the current sentence's end.
                        pendingMetadata?.endFrame = endFrame
                    }

                    try {
                        if (audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            audioTrack?.play()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to start AudioTrack", e)
                    }

                    audioTrack?.write(segment.pcm, 0, segment.pcm.size)
                    totalBytesWritten += segment.pcm.size
                }
                // Channel drained naturally — wait for hardware buffer to empty then notify
                if (isNarrating) {
                    val bytesQueued = totalBytesWritten
                    while (isNarrating) {
                        if (isPaused) {
                            delay(100)
                            continue
                        }
                        val head = (audioTrack?.let { presentedFrame(it) } ?: 0L) - frameBaseline
                        if (head * 2 >= bytesQueued) break
                        delay(100)
                    }
                    if (isNarrating) {
                        isNarrating = false
                        withContext(Dispatchers.Main) { notifyNarrationComplete() }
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
            while (isActive && isNarrating) {
                if (isPaused) {
                    delay(100)
                    continue
                }
                val head = (audioTrack?.let { presentedFrame(it) } ?: 0L) - frameBaseline

                // 1. Notify start for any sentence that has reached its startFrame
                //    but hasn't been notified yet.
                val iterator = sentenceMetadataQueue.iterator()
                while (iterator.hasNext()) {
                    val meta = iterator.next()
                    if (head >= meta.startFrame && head < meta.endFrame) {
                        if (!meta.isStartedNotified) {
                            meta.isStartedNotified = true
                            notifySentenceStarted(meta.text, meta.originalText)
                        }
                        // We only notify the first active one per tick
                        break 
                    } else if (head >= meta.endFrame) {
                        // Already finished playing. If we missed the start notification
                        // (e.g. very short sentence), notify it now before removing.
                        if (!meta.isStartedNotified) {
                            meta.isStartedNotified = true
                            notifySentenceStarted(meta.text, meta.originalText)
                        }
                        sentenceMetadataQueue.remove(meta)
                    } else {
                        // Future sentence
                        break
                    }
                }

                delay(30) // Faster polling for better sync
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

    /**
     * Stop the current narration session.
     *
     *   1. Flip isNarrating to false so producer/consumer see they should bail.
     *   2. Close the channel — wakes the consumer's for-loop with a clean EOF.
     *   3. Cancel both jobs (mostly a safety net after closing the channel).
     *   4. Pause and flush AudioTrack to silence any leftover buffered audio.
     */
    fun stop() {
        val wasNarrating = isNarrating
        isNarrating = false
        isPaused = false
        keepChannelOpen = false
        activeProducers.set(0)
        
        if (wasNarrating) notifyPlaybackStateChanged(false)

        try { synthesisChannel.close() } catch (_: Throwable) {}

        // Cancel all active synthesis jobs immediately
        synchronized(activeSynthesisJobs) {
            activeSynthesisJobs.forEach { it.cancel() }
            activeSynthesisJobs.clear()
        }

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

    suspend fun cloneVoice(wavName: String? = null) = synthesisMutex.withLock {
        if (!isEngineReady) {
            Log.e(TAG, "cloneVoice: engine not initialised, call start() first")
            return@withLock
        }

        val voicesDir = File(appContext.filesDir, "pocket_tts/voices")
        val wavFile = when {
            wavName != null -> File(voicesDir, wavName)
            else -> voicesDir.listFiles()
                ?.firstOrNull { it.name.endsWith(".wav", ignoreCase = true) }
        }

        if (wavFile == null || !wavFile.exists()) {
            Log.e(TAG, "cloneVoice: no .wav file found in ${voicesDir.absolutePath}")
            return@withLock
        }

        Log.i(TAG, "cloneVoice: using ${wavFile.name}")
        if (!loadVoiceFromWav(wavFile.absolutePath)) {
            Log.e(TAG, "cloneVoice: loadVoiceFromWav failed for ${wavFile.absolutePath}")
            return@withLock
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

    }

    suspend fun cloneVoiceBatch(wavPath: String, voiceBaseName: String, listener: CloneListener): Boolean = synthesisMutex.withLock {
        if (!isEngineReady) {
            Log.e(TAG, "cloneVoiceBatch: engine not initialised")
            return@withLock false
        }

        val voicesDir = File(appContext.filesDir, "pocket_tts/voices")
        if (!voicesDir.exists()) voicesDir.mkdirs()

        Log.i(TAG, "Starting nativeCloneVoiceBatch for $voiceBaseName")
        val success = nativeCloneVoiceBatch(wavPath, voicesDir.absolutePath, voiceBaseName, listener)

        if (success) {
            isInitialized = true
        } else {
            Log.e(TAG, "nativeCloneVoiceBatch failed")
        }
        success
    }

    fun pause() {
        isPaused = true
        try { audioTrack?.pause() } catch (_: Exception) {}
        notifyPlaybackStateChanged(false)
    }

    fun resume() {
        if (!isPaused) return
        isPaused = false
        try { audioTrack?.play() } catch (_: Exception) {}
        notifyPlaybackStateChanged(true)
    }

    /**
     * Prevents the synthesis channel from closing during a seamless voice switch.
     * Should be called before flushPending() and re-enqueuing.
     */
    fun prepareForSeamlessSwitch() {
        activeProducers.incrementAndGet()
    }

    /**
     * Releases the hold on the synthesis channel after a seamless switch.
     */
    fun finalizeSeamlessSwitch() {
        if (activeProducers.decrementAndGet() == 0 && isNarrating && !keepChannelOpen) {
            try { synthesisChannel.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Marks an open-ended reader stream as complete. Playback continues until all
     * synthesized audio has drained, then the normal completion callback fires.
     */
    fun finishNarration() {
        keepChannelOpen = false
        if (activeProducers.get() == 0 && isNarrating) {
            try { synthesisChannel.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Stops current synthesis and drains the channel. Does NOT stop AudioTrack
     * or clear the hardware buffer.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun flushPending() {
        synthesisGeneration.incrementAndGet()
        synchronized(activeSynthesisJobs) {
            activeSynthesisJobs.forEach { it.cancel() }
            activeSynthesisJobs.clear()
        }
        
        while (!synthesisChannel.isEmpty) {
            synthesisChannel.tryReceive()
        }
    }

    /**
     * Returns the original texts of sentences that are currently in the 
     * AudioTrack hardware buffer (passed to write() but not finished playing).
     */
    fun getSentencesInHardwareBuffer(): List<String> {
        return sentenceMetadataQueue.map { it.originalText }
    }

    fun isPlaying() = isNarrating && !isPaused
    fun isNarrating() = isNarrating

    fun release() {
        stop()
        try { audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
        releaseEngine()
        isInitialized = false
        isEngineReady = false
        isStarting = false
        engineLanguage = null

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
