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
    private val listeners = mutableListOf<PocketTtsListener>()

    fun setListener(listener: PocketTtsListener?) {
        this.listener = listener
    }

    fun addListener(listener: PocketTtsListener) {
        if (!listeners.contains(listener)) listeners.add(listener)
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

    private var isInitialized = false
    private var isEngineReady = false
    private var isHighPerformanceMode = false

    fun isInitialized(): Boolean = isInitialized
    
    private val synthesisGeneration = AtomicInteger(0)

    private var totalBytesWritten = 0L
    private val sentenceMetadataQueue = java.util.concurrent.ConcurrentLinkedQueue<SentenceMetadata>()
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
    @Volatile private var currentTemperature: Float = 0.7f
    @Volatile private var currentLsdSteps: Int = 1

    private val synthesisMutex = Mutex()
    private val enqueueMutex = Mutex()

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
    external fun synthesizeAudioChunk(text: String, temperature: Float, lsdSteps: Int): ByteBuffer?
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
            
            initializeEngine(language, voiceName, providersOverride)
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

    private suspend fun shouldEnterHighPerformanceMode(language: PocketTtsLanguage): Boolean = enqueueMutex.withLock {
        synthesisMutex.withLock {
            val modelsDir = File(appContext.filesDir, "pocket_tts/models/${language.modelPath}")
            // Temporary init for benchmark
            val benchmarkProviders = arrayOf("xnnpack")
            if (!initEngine(modelsDir.absolutePath, true, benchmarkProviders)) return@withLock false

            val voicesDir = File(appContext.filesDir, "pocket_tts/voices")
            val targetVoice = voicesDir.listFiles()
                ?.firstOrNull { it.name.endsWith(".safetensors", ignoreCase = true) }

            if (targetVoice == null || !loadVoice(targetVoice.absolutePath)) {
                releaseEngine()
                return@withLock false
            }

            val testText = "Benchmark."
            // Warmup
            repeat(2) { synthesizeAudioChunk(testText, 0.7f, 1) }

            val startTime = System.nanoTime()
            val buffer = synthesizeAudioChunk(testText, 0.7f, 1)
            val endTime = System.nanoTime()

            releaseEngine()

            if (buffer == null) return@withLock false

            val synthesisMs = (endTime - startTime) / 1_000_000
            val audioMs = (buffer.remaining() / 2) * 1000L / SAMPLE_RATE
            val rtf = if (audioMs > 0) synthesisMs.toDouble() / audioMs else 1.0

            Log.i(TAG, "Startup RTF check: $rtf (synth: ${synthesisMs}ms, audio: ${audioMs}ms)")
            rtf >= 1.0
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

        val text1  = preprocessText(text)
        val processedText = stripUnspokenCharacters(text1)
        val buffer = synthesizeAudioChunk(processedText, temperature, lsdSteps)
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
        notifyPlaybackStateChanged(true)
        activeProducers.set(0)
        synthesisGeneration.incrementAndGet()

        synthesisChannel = Channel(QUEUE_DEPTH)
        startPlaybackJobs()
        enqueue(text, temperature, lsdSteps, 0)
    }

    /**
     * Narrate a list of pre-split sentences. Avoids re-chunking on the main thread.
     */
    fun narrate(sentences: List<String>, temperature: Float = 0.7f, lsdSteps: Int = 1) {
        stop()
        if (!isInitialized) return

        isNarrating = true
        notifyPlaybackStateChanged(true)
        activeProducers.set(0)
        synthesisGeneration.incrementAndGet()

        synthesisChannel = Channel(QUEUE_DEPTH)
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
                if (activeProducers.decrementAndGet() == 0 && isNarrating) {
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
    fun enqueue(sentences: List<String>, temperature: Float = 0.7f, lsdSteps: Int = 1) {
        if (!isInitialized) return
        currentTemperature = temperature
        currentLsdSteps = lsdSteps

        Log.d(TAG, "enqueue called with ${sentences.size} sentences. isNarrating=$isNarrating")

        if (!isNarrating || synthesisChannel.isClosedForSend) {
            narrate(sentences, temperature, lsdSteps)
            return
        }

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
                if (activeProducers.decrementAndGet() == 0 && isNarrating) {
                    try {
                        synthesisChannel.close()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }


    // Text pre-processing
    // ---- URLs (TTS reads them character by character; usually best to drop) ---
    private val URL_REGEX = Regex("""\b(?:https?://|www\.)\S+""", RegexOption.IGNORE_CASE)

    // ---- Markdown structures: strip the syntax, keep the visible text --------
    private val MD_CODE_FENCE   = Regex("""```[\s\S]*?```""")
    private val MD_INLINE_CODE  = Regex("""`([^`\n]+)`""")
    private val MD_LINK         = Regex("""!?\[([^\]]*)\]\([^)]*\)""")          // [text](url) → text
    private val MD_HEADER       = Regex("""^\s{0,3}#{1,6}\s+""", RegexOption.MULTILINE)
    private val MD_BLOCKQUOTE   = Regex("""^\s{0,3}>+\s*""",   RegexOption.MULTILINE)
    private val MD_LIST_MARKER  = Regex("""^\s*(?:[-*+]|\d+\.)\s+""", RegexOption.MULTILINE)
    private val HORIZONTAL_RULE = Regex("""^\s*[-*=_─━═▬]{3,}\s*$""", RegexOption.MULTILINE)

    // ---- Pause-friendly substitutions ----------------------------------------
    private val ELLIPSIS   = Regex("""\.{3,}|\u2026""")          // ...  …
    private val EM_EN_DASH = Regex("""\s*[\u2013\u2014]\s*""")   // –  —

    // ---- The whitelist: anything outside this becomes a space ----------------
// Kept: letters (any script), digits, whitespace, sentence punctuation,
// apostrophe (in case this runs before contraction expansion), hyphen.
    private val NON_SPEAKABLE = Regex("""[^\p{L}\p{N}\s.,!?;:'\-]""")

    // ---- Cleanup -------------------------------------------------------------
    private val REPEATED_PUNCT     = Regex("""([.,!?;:])[.,!?;:]+""")  // !! → !  ?. → ?
    private val SPACE_BEFORE_PUNCT = Regex("""\s+([.,!?;:])""")
    private val MULTIPLE_SPACES    = Regex("""[ \t]+""")
    private val MULTIPLE_NEWLINES  = Regex("""\n{3,}""")

    private fun stripUnspokenCharacters(text: String): String {
        if (text.isEmpty()) return text

        var out = text

        // 1. Drop URLs entirely.
        out = out.replace(URL_REGEX, " ")

        // 2. Strip markdown wrappers, keeping the readable content.
        out = out.replace(MD_CODE_FENCE, " ")
        out = out.replace(MD_INLINE_CODE, "$1")
        out = out.replace(MD_LINK,        "$1")
        out = out.replace(MD_HEADER,      "")
        out = out.replace(MD_BLOCKQUOTE,  "")
        out = out.replace(MD_LIST_MARKER, "")
        out = out.replace(HORIZONTAL_RULE, "")

        // 3. Turn ellipsis / em-dash into a comma so TTS gets a natural pause
        //    instead of "dot dot dot" or silence.
        out = out.replace(ELLIPSIS,   ",")
        out = out.replace(EM_EN_DASH, ", ")

        // 4. Whitelist filter — strips $, #, *, +, =, (, ), {, }, [, ], <, >,
        //    |, \, /, ~, ^, &, @, %, box-drawing, geometric shapes, emoji, etc.
        out = out.replace(NON_SPEAKABLE, " ")

        // 5. Tidy up.
        out = out.replace(REPEATED_PUNCT,     "$1")
        out = out.replace(SPACE_BEFORE_PUNCT, "$1")
        out = out.replace(MULTIPLE_SPACES,    " ")
        out = out.replace(MULTIPLE_NEWLINES,  "\n\n")

        return out.trim()
    }
    // ---- Lookup tables -------------------------------------------------------

    private val APOSTROPHE_VARIANTS = "[\u2018\u2019\u02BC\u0060]".toRegex()

    // Adverbs that can sit between the auxiliary and the participle,
// e.g. "he'd never been", "she's just left".
    private val PERFECT_ADVERBS = setOf(
        "never", "already", "just", "ever", "always", "still",
        "barely", "hardly", "scarcely", "often", "sometimes",
        "recently", "finally", "actually", "really", "probably",
        "definitely", "certainly", "almost", "nearly"
    )

    // Common irregular past participles. Regular "-ed" forms are detected by suffix.
    private val PAST_PARTICIPLES = setOf(
        "been", "gone", "done", "seen", "taken", "made", "said", "had",
        "got", "gotten", "come", "become", "given", "found", "known",
        "thought", "told", "left", "felt", "brought", "kept", "held",
        "written", "eaten", "broken", "chosen", "spoken", "driven",
        "ridden", "fallen", "risen", "forgotten", "hidden", "stolen",
        "shown", "drawn", "flown", "grown", "thrown", "blown", "worn",
        "sworn", "torn", "born", "beaten", "bitten", "lost", "met",
        "paid", "sat", "stood", "won", "begun", "run", "sung", "swum",
        "rung", "drunk", "sunk", "caught", "taught", "bought", "sought",
        "fought", "built", "spent", "sent", "lent", "meant", "dealt",
        "slept", "swept", "wept", "crept", "spread", "shed", "fled",
        "led", "bled", "bred", "fed", "put", "set", "let", "cut", "hit",
        "hurt", "cost", "shut", "burst", "read", "heard", "lit",
        "swung", "stuck", "struck", "dug", "hung", "sold",
        "understood", "withstood", "forgiven", "forbidden"
    )

    private val WH_WORDS    = setOf("who", "what", "where", "when", "why", "how", "which")
    private val PRONOUNS_D  = setOf("i", "you", "he", "she", "it", "we", "they", "that", "there")
    private val PRONOUNS_S  = setOf("he", "she", "it", "that", "there", "here", "this")
    private val SUBJECT_PRONOUNS = setOf("he", "she", "it", "i", "you", "we", "they")

    // Unambiguous contractions (no context needed). Values are the canonical
// expansions; case is reapplied later.
    private val UNAMBIGUOUS_CONTRACTIONS = mapOf(
        // 'm
        "i'm" to "I am",
        "it's" to "its",
        // 're
        "we're" to "we are", "you're" to "you are", "they're" to "they are",
        "who're" to "who are", "what're" to "what are", "where're" to "where are",
        "there're" to "there are", "how're" to "how are",
        // 've
        "i've" to "I have", "we've" to "we have", "you've" to "you have",
        "they've" to "they have", "who've" to "who have", "what've" to "what have",
        "where've" to "where have", "there've" to "there have",
        "would've" to "would have", "could've" to "could have",
        "should've" to "should have", "might've" to "might have",
        "must've" to "must have",
        // 'll
        "i'll" to "I will", "we'll" to "we will", "you'll" to "you will",
        "he'll" to "he will", "she'll" to "she will", "it'll" to "it will",
        "they'll" to "they will", "who'll" to "who will",
        "what'll" to "what will", "that'll" to "that will",
        "there'll" to "there will",
        // n't
        "can't" to "cannot", "don't" to "do not", "doesn't" to "does not",
        "didn't" to "did not", "won't" to "will not", "wouldn't" to "would not",
        "shouldn't" to "should not", "couldn't" to "could not",
        "isn't" to "is not", "aren't" to "are not", "wasn't" to "was not",
        "weren't" to "were not", "hasn't" to "has not", "haven't" to "have not",
        "hadn't" to "had not", "mustn't" to "must not", "shan't" to "shall not",
        "mightn't" to "might not", "needn't" to "need not",
        "oughtn't" to "ought not", "daren't" to "dare not",
        "ain't" to "is not", // colloquial; pick the most common reading
        // misc
        "let's" to "lets", "y'all" to "you all",
        "ma'am" to "maam", "o'clock" to "o clock"
    )

    private val UNAMBIGUOUS_REGEX = Regex(
        "\\b(${UNAMBIGUOUS_CONTRACTIONS.keys.joinToString("|") { Regex.escape(it) }})\\b",
        RegexOption.IGNORE_CASE
    )

    // 'd / 's with a lookahead capturing up to two following words.
// The lookahead is wrapped in (?:...)? so it's optional at end-of-input.
    private val APOSTROPHE_D_REGEX = Regex(
        """\b(\w+)'d\b(?:(?=\s+(\w+)(?:\s+(\w+))?))?""",
        RegexOption.IGNORE_CASE
    )

    private val APOSTROPHE_S_REGEX = Regex("""\b(\w+)'s\b""", RegexOption.IGNORE_CASE)

    private val POSSESSIVE_S_APOSTROPHE = Regex("""([A-Za-z])s'\b""")
    private val POSSESSIVE_APOSTROPHE_S = Regex("""([A-Za-z])'s\b""")

// ---- Helpers -------------------------------------------------------------

    private fun looksLikePastParticiple(word: String): Boolean {
        if (word.isBlank()) return false
        val w = word.lowercase()
        return w in PAST_PARTICIPLES || (w.length > 2 && w.endsWith("ed"))
    }

    /** Reapply the casing of [original] (the matched contraction) to [replacement]. */
    private fun applyCase(original: String, replacement: String): String {
        val letters = original.filter { it.isLetter() }
        if (letters.isEmpty()) return replacement
        return when {
            letters.length > 1 && letters.all { it.isUpperCase() } -> replacement.uppercase()
            original.first { it.isLetter() }.isUpperCase() ->
                replacement.replaceFirstChar { it.uppercase() }
            else -> replacement
        }
    }

// ---- Main ---------------------------------------------------------------

    private fun preprocessText(text: String): String {
        if (text.isEmpty()) return text

        // 0. Normalize apostrophes to standard ones for contraction matching
        val normalized = text.replace("[\u2018\u2019\u0060]".toRegex(), "'")

        // 1. Expand unambiguous contractions.
        var out = UNAMBIGUOUS_REGEX.replace(normalized) { m ->
            val expansion = UNAMBIGUOUS_CONTRACTIONS[m.value.lowercase()] ?: m.value
            applyCase(m.value, expansion)
        }

        // 2. Resolve 'd → would / had / did using next-word context.
        out = APOSTROPHE_D_REGEX.replace(out) { m ->
            val word = m.groupValues[1]
            val key  = word.lowercase()
            val w1   = m.groupValues.getOrNull(2)?.lowercase().orEmpty()
            val w2   = m.groupValues.getOrNull(3)?.lowercase().orEmpty()
            val effectiveNext = if (w1 in PERFECT_ADVERBS) w2 else w1

            val resolved = when {
                w1 == "better"             -> "$word had"      // "I'd better go"
                w1 == "rather"             -> "$word would"    // "I'd rather not"
                key in WH_WORDS            ->
                    if (looksLikePastParticiple(effectiveNext)) "$word had"
                    else "$word did"                           // "Where'd you go?"
                key in PRONOUNS_D          ->
                    if (looksLikePastParticiple(effectiveNext)) "$word had"
                    else "$word would"
                else                       -> "${word}d"       // unknown: drop apostrophe
            }
            applyCase(m.value, resolved)
        }

        // 3. Resolve 's → is / has / possessive using next-word context.
        out = APOSTROPHE_S_REGEX.replace(out) { m ->
            val word = m.groupValues[1]
            val key  = word.lowercase()
            val w1   = m.groupValues.getOrNull(2)?.lowercase().orEmpty()
            val w2   = m.groupValues.getOrNull(3)?.lowercase().orEmpty()
            // For "Where's he gone?" — skip past the pronoun to find the participle.
            val effectiveNext = when {
                w1 in PERFECT_ADVERBS                                -> w2
                key in WH_WORDS && w1 in SUBJECT_PRONOUNS            -> w2
                else                                                 -> w1
            }
            val resolved = when {
                looksLikePastParticiple(effectiveNext)               -> "$word has"
                effectiveNext == "got" || effectiveNext == "gotten"  -> "$word has"
                key in PRONOUNS_S || key in WH_WORDS                 -> "${word}s"
                // Possessive on a noun: drop apostrophe. If the word already
                // ends in 's' (e.g. "James's", "boss's"), don't double it up.
                word.endsWith("s", ignoreCase = true)                -> word
                else                                                 -> "${word}s"
            }
            applyCase(m.value, resolved)
        }

        // 4. Mop up plural possessives and any remaining 's possessives.
        out = out.replace(POSSESSIVE_S_APOSTROPHE, "$1s")
        out = out.replace(POSSESSIVE_APOSTROPHE_S, "$1s")

        // 5. Strip any leftover stray apostrophes (e.g. "rock 'n' roll").
        return out.replace("'", "")
    }

    private fun startPlaybackJobs() {
        // Tracks the metadata for the sentence currently being streamed in, so
        // continuation chunks can extend its endFrame in place.
        var pendingMetadata: SentenceMetadata? = null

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
                        val head = audioTrack?.playbackHeadPosition?.toLong() ?: 0L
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
                val head = try {
                    audioTrack?.playbackHeadPosition?.toLong() ?: 0L
                } catch (e: Exception) { 0L }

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
        val wasNarrating = isNarrating
        isNarrating = false
        isPaused = false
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

    suspend fun cloneVoiceBatch(wavPath: String, voiceBaseName: String, listener: CloneListener) = synthesisMutex.withLock {
        if (!isEngineReady) {
            Log.e(TAG, "cloneVoiceBatch: engine not initialised")
            return@withLock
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
        if (activeProducers.decrementAndGet() == 0 && isNarrating) {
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