package com.krossreg.frostbooksplayer.core.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import audio.soniqo.speech.ModelManager
import audio.soniqo.speech.SpeechSynthesizer
import audio.soniqo.speech.SpeechSynthesizerConfig
import audio.soniqo.speech.TtsModel
import com.krossreg.frostbooksplayer.R
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Narration engine backed by the Supertonic-3 LiteRT model shipped inside
 * `audio.soniqo:speech`. Synthesis runs through [SpeechSynthesizer] (four
 * LiteRT graphs loaded by the SDK's native runtime) and plays back on this
 * class's own [AudioTrack], following the same producer/consumer +
 * hardware-position tracking architecture as [com.example.pocket_tts_engine.PocketTtsManager]
 * so highlighting and transport behavior stay identical across engines.
 *
 * Unlike the Pocket engine, Supertonic is G2P-free: its unicode indexer
 * consumes raw text directly. Sentences are handed to the synthesizer as-is
 * (trimmed only) — none of PocketTtsEngine's contraction expansion or
 * unspoken-character grammar applies here by design.
 *
 * Voice selection: the downloaded bundle ships ten voice styles (F1–F5,
 * M1–M5) but `SpeechSynthesizer` exposes no style parameter in 0.0.17, so
 * the bundle's default style always narrates.
 */
class SupertonicTtsEngine private constructor(context: Context) : NarrationEngine {

    private val appContext = context.applicationContext

    // Resolved per read, never cached: the singleton outlives configuration
    // changes and must always observe the live preference store.
    private fun ttsPreferences() =
        appContext.getSharedPreferences(appContext.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)

    // ── Coroutine topology (mirrors PocketTtsManager) ────────────────────────
    // Synthesis on Dispatchers.Default; playback pinned to its own thread so
    // AudioTrack.write() can never starve the synthesizer pool; tracking on a
    // third thread because write() blocks the playback thread while position
    // polling must continue.
    private val synthesisScope =
        CoroutineScope(Dispatchers.Default + SupervisorJob() + CoroutineName("supertonic-tts-synth"))
    private val playbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "supertonic-tts-playback").apply { priority = Thread.NORM_PRIORITY + 1 }
    }
    private val playbackDispatcher = playbackExecutor.asCoroutineDispatcher()
    private val playbackScope =
        CoroutineScope(playbackDispatcher + SupervisorJob() + CoroutineName("supertonic-tts-play"))
    private val trackingExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "supertonic-tts-tracking").apply { priority = Thread.NORM_PRIORITY }
    }
    private val trackingDispatcher = trackingExecutor.asCoroutineDispatcher()
    private val trackingScope =
        CoroutineScope(trackingDispatcher + SupervisorJob() + CoroutineName("supertonic-tts-track"))

    private var listener: NarrationListener? = null
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<NarrationListener>()

    override val engineId: TtsEngineId = TtsEngineId.SUPERTONIC3

    override fun setListener(listener: NarrationListener?) {
        this.listener = listener
    }

    override fun addListener(listener: NarrationListener) {
        this.listeners.addIfAbsent(listener)
    }

    override fun removeListener(listener: NarrationListener) {
        this.listeners.remove(listener)
    }

    private fun notifySentenceStarted(text: String, originalText: String) {
        Handler(Looper.getMainLooper()).post {
            listener?.onSentenceStarted(text, originalText)
            listeners.forEach { it.onSentenceStarted(text, originalText) }
        }
    }

    private fun notifyNarrationComplete() {
        Handler(Looper.getMainLooper()).post {
            listener?.onNarrationComplete()
            listeners.forEach { it.onNarrationComplete() }
        }
    }

    private fun notifyPlaybackStateChanged(isPlaying: Boolean) {
        Handler(Looper.getMainLooper()).post {
            listener?.onPlaybackStateChanged(isPlaying)
            listeners.forEach { it.onPlaybackStateChanged(isPlaying) }
        }
    }

    override fun fireSentenceStarted(text: String, originalText: String) =
        notifySentenceStarted(text, originalText)

    override fun fireNarrationComplete() = notifyNarrationComplete()

    // ── Engine lifecycle ─────────────────────────────────────────────────────

    /**
     * Guards native-synthesizer access (create, synthesize, stop, close).
     * A plain lock, not a Mutex: [synthesizeBlocking] and [stop] are blocking
     * API called from arbitrary threads, and no holder ever suspends inside.
     */
    private val nativeLock = Any()

    /** Serializes producer loops so sentence order matches enqueue order. */
    private val enqueueMutex = Mutex()

    @Volatile private var synthesizer: SpeechSynthesizer? = null
    @Volatile private var isInitialized = false
    @Volatile private var isStarting = false

    override fun isInitialized(): Boolean = isInitialized

    /**
     * Ensures the Supertonic-3 model bundle is on disk (downloading with
     * progress reporting when needed) and the native graphs are loaded.
     * Safe to call repeatedly; returns false when anything fails.
     */
    suspend fun ensureReady(onProgress: ((message: String) -> Unit)? = null): Boolean {
        if (isInitialized) return true
        if (!Process.is64Bit()) {
            Log.e(TAG, "Supertonic requires a 64-bit device")
            return false
        }
        if (isStarting) return false
        isStarting = true
        try {
            if (isInitialized) return true

            val ready = ModelManager.areTtsModelsReady(appContext, ttsModel = TtsModel.SUPERTONIC)
            if (!ready) {
                onProgress?.invoke(appContext.getString(R.string.tts_supertonic_downloading))
                try {
                    ModelManager.ensureTtsModels(
                        context = appContext,
                        ttsModel = TtsModel.SUPERTONIC,
                        onProgress = { progress ->
                            val mb = progress.totalBytesDownloaded / BYTES_PER_MB
                            val totalMb = progress.totalBytes / BYTES_PER_MB
                            onProgress?.invoke(
                                if (totalMb > 0) {
                                    appContext.getString(R.string.tts_supertonic_download_progress, mb, totalMb)
                                } else {
                                    appContext.getString(R.string.tts_supertonic_downloading)
                                },
                            )
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The SDK already retried with backoff; surface as failure
                    // instead of crashing the caller's coroutine scope.
                    Log.e(TAG, "Supertonic model download failed", e)
                    return false
                }
            }
            onProgress?.invoke(appContext.getString(R.string.tts_loading_voice))

            // Heavy native load happens off the caller's thread.
            val created = withContext(Dispatchers.IO) { createSynthesizer() }
            if (created == null) {
                Log.e(TAG, "Supertonic synthesizer creation failed")
                return false
            }
            Log.i(TAG, "Supertonic engine ready (${created.sampleRate} Hz)")
            return true
        } finally {
            isStarting = false
        }
    }

    /** Creates the native graphs; true initialization lands in [synthesizer] + [isInitialized]. */
    private fun createSynthesizer(): SpeechSynthesizer? = synchronized(nativeLock) {
        if (isInitialized) return synthesizer
        runCatching {
            SpeechSynthesizer(
                SpeechSynthesizerConfig(
                    modelDir = ModelManager.ttsModelDir(appContext),
                    useNnapi = false,
                    ttsModel = TtsModel.SUPERTONIC,
                ),
            )
        }.onFailure { Log.e(TAG, "Failed to create Supertonic synthesizer", it) }.getOrNull()?.let { created ->
            synthesizer = created
            isInitialized = true
            created
        }
    }

    override val sampleRateHz: Int
        get() = synthesizer?.sampleRate ?: DEFAULT_SAMPLE_RATE_HZ

    // ── Narration state ──────────────────────────────────────────────────────

    private var audioTrack: AudioTrack? = null
    private val synthesisGeneration = AtomicInteger(0)
    private val activeProducers = AtomicInteger(0)
    private val activeSynthesisJobs = java.util.Collections.synchronizedSet(mutableSetOf<Job>())

    @Volatile private var isNarrating = false
    @Volatile private var isPaused = false

    /** Keeps the playback consumer alive while the reader loads another chapter. */
    @Volatile private var keepChannelOpen = false

    @Volatile private var totalBytesWritten = 0L
    private val sentenceMetadataQueue = java.util.concurrent.ConcurrentLinkedQueue<SentenceMetadata>()
    private val audioTimestamp = AudioTimestamp()

    private var playbackJob: Job? = null
    private var trackingJob: Job? = null

    @Volatile private var synthesisChannel: Channel<AudioSegment> = Channel(QUEUE_DEPTH)

    class SentenceMetadata(
        val text: String,
        val originalText: String,
        val startFrame: Long,
        @Volatile var endFrame: Long,
    ) {
        @Volatile var isStartedNotified: Boolean = false
    }

    /** One PCM segment on the synthesis → playback channel. Supertonic emits exactly one segment per sentence. */
    private data class AudioSegment(
        val pcm: ByteArray,
        val processed: String? = null,
        val original: String? = null,
    )

    /**
     * The frame being rendered at the speaker right now, latency-compensated
     * via [AudioTrack.getTimestamp]; falls back to the mixer head position.
     * Same rationale as the Pocket engine: the raw head runs ahead of acoustic
     * output by the device output-pipeline latency.
     */
    private fun presentedFrame(track: AudioTrack): Long {
        return try {
            if (track.getTimestamp(audioTimestamp)) {
                val elapsedNs = (System.nanoTime() - audioTimestamp.nanoTime).coerceAtLeast(0L)
                audioTimestamp.framePosition + elapsedNs * sampleRateHz / 1_000_000_000L
            } else {
                track.playbackHeadPosition.toLong()
            }
        } catch (e: Exception) {
            track.playbackHeadPosition.toLong()
        }
    }

    // ── Narration entry points ───────────────────────────────────────────────

    override fun isPlaying(): Boolean = isNarrating && !isPaused

    override fun isNarrating(): Boolean = isNarrating

    override fun speak(text: String, temperature: Float, lsdSteps: Int) {
        narrate(listOf(text), temperature, lsdSteps)
    }

    override fun narrate(
        sentences: List<String>,
        temperature: Float,
        lsdSteps: Int,
        keepChannelOpen: Boolean,
    ) {
        stop()
        if (!isInitialized) {
            Log.w(TAG, "narrate() called before ensureReady() finished")
            return
        }

        isNarrating = true
        this.keepChannelOpen = keepChannelOpen
        notifyPlaybackStateChanged(true)
        activeProducers.set(0)
        synthesisGeneration.incrementAndGet()

        synthesisChannel = Channel(QUEUE_DEPTH)
        // Fresh track per narration so baseline and every position read share
        // one zero-based frame clock — see PocketTtsManager.narrate for the
        // highlight-burst failure mode this avoids.
        setupAudioTrack()
        startPlaybackJobs()
        produce(sentences)
    }

    override fun enqueue(
        sentences: List<String>,
        temperature: Float,
        lsdSteps: Int,
        keepChannelOpen: Boolean,
    ) {
        if (!isInitialized) return
        if (!isNarrating || synthesisChannel.isClosedForSend) {
            narrate(sentences, temperature, lsdSteps, keepChannelOpen)
            return
        }
        if (keepChannelOpen) this.keepChannelOpen = true
        produce(sentences)
    }

    private fun produce(sentences: List<String>) {
        activeProducers.incrementAndGet()
        val generation = synthesisGeneration.get()
        synthesisScope.launch {
            val currentJob = coroutineContext[Job]!!
            activeSynthesisJobs.add(currentJob)
            try {
                // The lock keeps concurrent producers from interleaving
                // sentence order on the channel (same contract as Pocket).
                enqueueMutex.withLock {
                    sentences.forEach { original ->
                        if (!isNarrating || !isActive || generation != synthesisGeneration.get()) return@forEach
                        synthesizeAndForward(original, generation)
                    }
                }
            } finally {
                activeSynthesisJobs.remove(currentJob)
                // keepChannelOpen mirrors PocketTtsManager: it is set before
                // produce() runs, so checking the field alone matches the
                // pocket close condition exactly.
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
     * Synthesize one sentence and forward its PCM to the playback channel.
     * Raw text only — trimming is the sole transformation (G2P-free engine;
     * Pocket's preprocessing deliberately does not apply).
     */
    private suspend fun synthesizeAndForward(original: String, generation: Int) {
        if (!isNarrating || generation != synthesisGeneration.get()) return
        val trimmed = original.trim()
        if (trimmed.isEmpty()) return

        try {
            val result = synchronized(nativeLock) {
                val active = synthesizer ?: return
                if (!isNarrating || generation != synthesisGeneration.get()) return
                active.synthesize(trimmed, resolveLanguageTag())
            }
            if (!isNarrating || generation != synthesisGeneration.get()) return
            if (result.pcm16.isEmpty()) {
                Log.w(TAG, "Synthesis produced no audio for: $trimmed")
                return
            }
            // Blocking send gives natural backpressure: while the channel is
            // full this synthesis thread parks until a slot opens; a closed
            // channel (stop()) returns Closed and the remainder is dropped,
            // ending native work for this sentence.
            val sent = synthesisChannel.trySendBlocking(AudioSegment(result.pcm16, trimmed, original))
            if (sent.isClosed) {
                Log.d(TAG, "Playback channel closed mid-sentence; dropping remainder")
            }
        } catch (e: Exception) {
            if (isNarrating && generation == synthesisGeneration.get()) {
                Log.e(TAG, "Synthesis failed for: $trimmed", e)
            }
        }
    }

    /** ISO 639-1 tag derived from the shared `tts_language` preference (e.g. "en-US" → "en"). */
    internal fun resolveLanguageTag(): String {
        val saved = ttsPreferences().getString("tts_language", null)?.trim().orEmpty()
        if (saved.isEmpty() || saved.equals("auto", ignoreCase = true)) return DEFAULT_LANGUAGE_TAG
        val base = saved.substringBefore('-').substringBefore('_').lowercase()
        return base.ifEmpty { DEFAULT_LANGUAGE_TAG }
    }

    // ── Playback ─────────────────────────────────────────────────────────────

    private fun setupAudioTrack() {
        if (audioTrack != null) {
            try {
                audioTrack?.stop()
                audioTrack?.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing AudioTrack", e)
            }
        }

        val rate = sampleRateHz
        val bytesPerSecond = rate * NarrationEngine.BYTES_PER_SAMPLE
        val bufferSizeInBytes = (bytesPerSecond * BUFFER_SIZE_SECONDS).toInt()
        val minBufferSize = AudioTrack.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = bufferSizeInBytes.coerceAtLeast(minBufferSize)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack?.play()
    }

    private fun startPlaybackJobs() {
        var pendingMetadata: SentenceMetadata? = null
        val frameBaseline = audioTrack?.let { presentedFrame(it) } ?: 0L

        playbackJob = playbackScope.launch {
            try {
                for (segment in synthesisChannel) {
                    if (!isNarrating) break

                    val startFrame = totalBytesWritten / NarrationEngine.BYTES_PER_SAMPLE
                    val numFrames = segment.pcm.size / NarrationEngine.BYTES_PER_SAMPLE.toLong()
                    val endFrame = startFrame + numFrames

                    if (segment.processed != null && segment.original != null) {
                        val meta = SentenceMetadata(
                            segment.processed, segment.original, startFrame, endFrame,
                        )
                        sentenceMetadataQueue.add(meta)
                        pendingMetadata = meta
                    } else {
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
                // Channel drained — wait for the hardware buffer to empty,
                // pausing the clock while paused, then notify completion.
                if (isNarrating) {
                    val bytesQueued = totalBytesWritten
                    while (isNarrating) {
                        if (isPaused) {
                            delay(100)
                            continue
                        }
                        val head =
                            (audioTrack?.let { presentedFrame(it) } ?: 0L) - frameBaseline
                        if (head * NarrationEngine.BYTES_PER_SAMPLE >= bytesQueued) break
                        delay(100)
                    }
                    if (isNarrating) {
                        isNarrating = false
                        notifyNarrationComplete()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Playback consumer ended: ${e.message}")
            }
        }

        trackingJob = trackingScope.launch {
            while (isActive && isNarrating) {
                if (isPaused) {
                    delay(100)
                    continue
                }
                val head = (audioTrack?.let { presentedFrame(it) } ?: 0L) - frameBaseline

                val iterator = sentenceMetadataQueue.iterator()
                while (iterator.hasNext()) {
                    val meta = iterator.next()
                    if (head >= meta.startFrame && head < meta.endFrame) {
                        if (!meta.isStartedNotified) {
                            meta.isStartedNotified = true
                            notifySentenceStarted(meta.text, meta.originalText)
                        }
                        break
                    } else if (head >= meta.endFrame) {
                        if (!meta.isStartedNotified) {
                            meta.isStartedNotified = true
                            notifySentenceStarted(meta.text, meta.originalText)
                        }
                        sentenceMetadataQueue.remove(meta)
                    } else {
                        break
                    }
                }

                delay(30)
            }
        }
    }

    // ── Session control ──────────────────────────────────────────────────────

    override fun finishNarration() {
        keepChannelOpen = false
        if (activeProducers.get() == 0 && isNarrating) {
            try {
                synthesisChannel.close()
            } catch (_: Throwable) {
            }
        }
    }

    override fun prepareForSeamlessSwitch() {
        activeProducers.incrementAndGet()
    }

    override fun finalizeSeamlessSwitch() {
        if (activeProducers.decrementAndGet() == 0 && isNarrating && !keepChannelOpen) {
            try {
                synthesisChannel.close()
            } catch (_: Throwable) {
            }
        }
    }

    override fun flushPending() {
        synthesisGeneration.incrementAndGet()
        synchronized(activeSynthesisJobs) {
            activeSynthesisJobs.forEach { it.cancel() }
            activeSynthesisJobs.clear()
        }
        while (!synthesisChannel.isEmpty) {
            synthesisChannel.tryReceive()
        }
    }

    override fun getSentencesInHardwareBuffer(): List<String> =
        sentenceMetadataQueue.map { it.originalText }

    /**
     * Stops the current session: producers/consumers bail, queued audio is
     * dropped, in-flight native synthesis aborts, and the track buffer is
     * flushed so nothing stale plays.
     */
    override fun stop() {
        val wasNarrating = isNarrating
        isNarrating = false
        isPaused = false
        keepChannelOpen = false
        activeProducers.set(0)

        if (wasNarrating) notifyPlaybackStateChanged(false)

        try {
            synthesisChannel.close()
        } catch (_: Throwable) {
        }

        synchronized(activeSynthesisJobs) {
            activeSynthesisJobs.forEach { it.cancel() }
            activeSynthesisJobs.clear()
        }

        // Abort any native synthesis blocked inside the LiteRT graphs.
        // Deliberately NOT under nativeLock: stop() must stay responsive while
        // a long sentence occupies the lock — the SDK's own TextToSpeechService
        // calls stop() from another thread the same way. The volatile read
        // makes this safe.
        runCatching { synthesizer?.stop() }

        playbackJob?.cancel()
        trackingJob?.cancel()
        playbackJob = null
        trackingJob = null

        sentenceMetadataQueue.clear()
        totalBytesWritten = 0

        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack stop/flush failed: ${e.message}")
        }
    }

    override fun pause() {
        isPaused = true
        try {
            audioTrack?.pause()
        } catch (_: Exception) {
        }
        notifyPlaybackStateChanged(false)
    }

    override fun resume() {
        if (!isPaused) return
        isPaused = false
        try {
            audioTrack?.play()
        } catch (_: Exception) {
        }
        notifyPlaybackStateChanged(true)
    }

    override fun synthesizeBlocking(text: String, temperature: Float, lsdSteps: Int): ByteArray? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        try {
            synchronized(nativeLock) {
                val active = synthesizer ?: return null
                val result = active.synthesize(trimmed, resolveLanguageTag())
                return result.pcm16.takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Blocking synthesis failed for Cast stream", e)
            return null
        }
    }

    /** Frees native graph memory. The engine can re-[ensureReady] afterwards. */
    fun release() {
        stop()
        synchronized(nativeLock) {
            runCatching { synthesizer?.close() }
            synthesizer = null
            isInitialized = false
        }
        isStarting = false

        synthesisScope.cancel()
        playbackScope.cancel()
        trackingScope.cancel()
        playbackExecutor.shutdown()
        trackingExecutor.shutdown()
    }

    companion object {
        private const val TAG = "SupertonicTtsEngine"

        /** Nominal Supertonic-3 output rate; the loaded graphs report the authoritative value. */
        const val DEFAULT_SAMPLE_RATE_HZ = 44_100
        private const val DEFAULT_LANGUAGE_TAG = "en"
        private const val BUFFER_SIZE_SECONDS = 1.5
        private const val BYTES_PER_MB = 1_000_000L

        // Whole-sentence segments are larger than the Pocket engine's ~1.2 s
        // streaming chunks; six slots bound prefetch memory (~a few MB) while
        // still hiding several seconds of synthesis latency.
        private const val QUEUE_DEPTH = 6

        @Volatile
        private var instance: SupertonicTtsEngine? = null

        fun getInstance(context: Context): SupertonicTtsEngine =
            instance ?: synchronized(this) {
                instance ?: SupertonicTtsEngine(context.applicationContext).also { instance = it }
            }

        /** Clears the process singleton. VisibleForTesting: Robolectric recreates the application per test method. */
        @androidx.annotation.VisibleForTesting
        internal fun resetInstanceForTest() {
            synchronized(this) { instance = null }
        }
    }
}
