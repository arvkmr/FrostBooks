package com.krossreg.frostbooksplayer.core.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.core.content.edit
import com.example.pocket_tts_engine.TtsTextProcessor
import com.krossreg.frostbooksplayer.BuildConfig
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.voice.VoiceManager
import com.krossreg.frostbooksplayer.core.voice.VoiceSpeedVariants
import com.krossreg.tts.api.PreparedVoice
import com.krossreg.tts.api.TtsBackend
import com.krossreg.tts.api.TtsEngineAvailability
import com.krossreg.tts.api.TtsEngineId
import com.krossreg.tts.api.TtsNarrationListener
import com.krossreg.tts.api.TtsPcmSink
import com.krossreg.tts.api.TtsPreparationListener
import com.krossreg.tts.api.TtsSynthesisDiagnostics
import com.krossreg.tts.api.TtsSynthesisOptions
import com.krossreg.tts.qwen.QwenTtsBackend
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class TtsNarrationManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(
        appContext.getString(R.string.preferences_open_books),
        Context.MODE_PRIVATE,
    )
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<TtsNarrationListener>()

    private val synthesisScope = CoroutineScope(
        Dispatchers.Default + SupervisorJob() + CoroutineName("tts-synthesis"),
    )
    private val qwenSynthesisExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(
            {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                    .onFailure { Log.w(TAG, "Could not raise Qwen synthesis priority", it) }
                runnable.run()
            },
            "qwen-tts-synthesis",
        ).apply { priority = Thread.NORM_PRIORITY + 1 }
    }
    private val qwenSynthesisDispatcher = qwenSynthesisExecutor.asCoroutineDispatcher()
    private val qwenSynthesisScope = CoroutineScope(
        qwenSynthesisDispatcher + SupervisorJob() + CoroutineName("qwen-tts-synthesis"),
    )
    private val playbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tts-playback").apply { priority = Thread.NORM_PRIORITY + 1 }
    }
    private val playbackScope = CoroutineScope(
        playbackExecutor.asCoroutineDispatcher() + SupervisorJob(),
    )
    private val trackingExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tts-tracking")
    }
    private val trackingScope = CoroutineScope(
        trackingExecutor.asCoroutineDispatcher() + SupervisorJob(),
    )

    private val backends: Map<TtsEngineId, TtsBackend> by lazy {
        mapOf(
            TtsEngineId.POCKET_TTS to PocketTtsBackend(appContext),
            TtsEngineId.QWEN3_TTS to QwenTtsBackend(appContext),
        )
    }

    @Volatile private var activeBackend: TtsBackend? = null
    @Volatile private var activeVoice: PreparedVoice? = null
    @Volatile private var initialized = false
    @Volatile private var narrating = false
    @Volatile private var paused = false
    @Volatile private var keepChannelOpen = false
    @Volatile private var temperature = 0.7f
    @Volatile private var diffusionSteps = 1
    @Volatile private var playbackSpeed = normalizePlaybackSpeed(
        preferences.getFloat(PLAYBACK_SPEED_PREFERENCE_KEY, 1f),
    )
    @Volatile private var qwenSecondsPerCharacter =
        QwenNarrationChunker.DEFAULT_SECONDS_PER_CHARACTER
    private val generation = AtomicInteger(0)
    private val activeProducers = AtomicInteger(0)
    private val seamlessHolds = AtomicInteger(0)
    private val producerJobs = java.util.Collections.synchronizedSet(mutableSetOf<Job>())

    private data class QwenRequest(
        val sentences: List<String>,
        val temperature: Float,
        val diffusionSteps: Int,
        val closeAfter: Boolean,
    )

    private data class AudioSegment(
        val pcm: ByteArray,
        val markers: List<SentenceMarker> = emptyList(),
        val generation: Int,
    )

    private data class SentenceMarker(
        val processed: String,
        val original: String,
        /** Offset from the start of this PCM segment, in mono PCM frames. */
        val frameOffset: Long,
    )

    private class SentenceMetadata(
        val processed: String,
        val original: String,
        val startFrame: Long,
        @Volatile var endFrame: Long,
    ) {
        @Volatile var notified = false
    }

    @Volatile private var channel = Channel<AudioSegment>(QUEUE_DEPTH)
    @Volatile private var qwenRequests = Channel<QwenRequest>(QWEN_REQUEST_QUEUE_DEPTH)
    private val metadata = java.util.concurrent.ConcurrentLinkedQueue<SentenceMetadata>()
    private var audioTrack: AudioTrack? = null
    private val timestamp = AudioTimestamp()
    private var bytesWritten = 0L
    private var playbackJob: Job? = null
    private var trackingJob: Job? = null

    fun selectedEngineId(): TtsEngineId = TtsEngineId.fromPreference(
        preferences.getString(PREFERENCE_KEY, TtsEngineId.POCKET_TTS.preferenceValue),
    )

    fun availability(id: TtsEngineId): TtsEngineAvailability =
        backends.getValue(id).availability()

    suspend fun selectEngine(id: TtsEngineId): Result<Unit> = runCatching {
        val availability = availability(id)
        check(availability.available) { availability.reason ?: "${id.displayName} unavailable" }
        stop()
        val previous = activeBackend
        if (previous?.id != id) previous?.close()
        activeBackend = null
        activeVoice = null
        initialized = false
        preferences.edit { putString(PREFERENCE_KEY, id.preferenceValue) }
    }

    suspend fun prepareSelectedVoice(
        voiceId: String,
        speed: String,
        listener: TtsPreparationListener? = null,
    ): Result<PreparedVoice> {
        val backend = backends.getValue(selectedEngineId())
        val voiceManager = VoiceManager(appContext)
        val source = voiceManager.resolveSourceWav(voiceId, listener)
            ?: return Result.failure(IllegalStateException("No source WAV for $voiceId"))
        return backend.prepareVoice(
            sourceWav = source,
            voiceId = voiceId,
            effectivePlaybackRate = VoiceSpeedVariants.multiplier(speed),
            listener = listener,
        )
    }

    suspend fun initialize(voice: PreparedVoice): Result<Unit> {
        val backend = backends.getValue(voice.engineId)
        if (activeBackend !== backend) {
            stop()
            activeBackend?.close()
            activeBackend = backend
            initialized = false
        }
        val result = backend.initialize(voice)
        if (result.isSuccess) {
            activeVoice = voice
            initialized = true
            setupAudioTrack()
        }
        return result
    }

    suspend fun switchVoice(voice: PreparedVoice): Result<Unit> {
        val backend = activeBackend
        if (backend == null || backend.id != voice.engineId || !initialized) {
            return initialize(voice)
        }
        return backend.switchVoice(voice).onSuccess {
            activeVoice = voice
            applyPlaybackRate()
        }
    }

    fun isInitialized(): Boolean = initialized
    fun isNarrating(): Boolean = narrating
    fun isPlaying(): Boolean = narrating && !paused

    fun updateParameters(temperature: Float, diffusionSteps: Int) {
        this.temperature = temperature
        this.diffusionSteps = diffusionSteps.coerceAtLeast(1)
    }

    /** Changes only PCM presentation speed; synthesis and voice artifacts are untouched. */
    fun setPlaybackSpeed(speed: Float) {
        playbackSpeed = normalizePlaybackSpeed(speed)
        preferences.edit { putFloat(PLAYBACK_SPEED_PREFERENCE_KEY, playbackSpeed) }
        applyPlaybackRate()
    }

    fun getPlaybackSpeed(): Float = playbackSpeed

    fun setListener(listener: TtsNarrationListener?) {
        listeners.clear()
        if (listener != null) listeners.add(listener)
    }

    fun addListener(listener: TtsNarrationListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: TtsNarrationListener) {
        listeners.remove(listener)
    }

    fun fireSentenceStarted(text: String, originalText: String = text) {
        mainHandler.post { listeners.forEach { it.onSentenceStarted(text, originalText) } }
    }

    fun fireNarrationComplete() {
        mainHandler.post { listeners.forEach { it.onNarrationComplete() } }
    }

    private fun notifyPlaybackState(playing: Boolean) {
        mainHandler.post { listeners.forEach { it.onPlaybackStateChanged(playing) } }
    }

    fun speak(text: String, temperature: Float = 0.7f, diffusionSteps: Int = 1) {
        narrate(listOf(text), temperature, diffusionSteps)
    }

    fun narrate(
        sentences: List<String>,
        temperature: Float = 0.7f,
        diffusionSteps: Int = 1,
        keepChannelOpen: Boolean = false,
    ) {
        stop()
        if (!initialized || sentences.isEmpty()) return
        narrating = true
        paused = false
        this.keepChannelOpen = keepChannelOpen
        this.temperature = temperature
        this.diffusionSteps = diffusionSteps.coerceAtLeast(1)
        if (activeBackend?.id == TtsEngineId.QWEN3_TTS) {
            qwenSecondsPerCharacter = QwenNarrationChunker.DEFAULT_SECONDS_PER_CHARACTER
        }
        generation.incrementAndGet()
        channel = Channel(QUEUE_DEPTH)
        qwenRequests = Channel(QWEN_REQUEST_QUEUE_DEPTH)
        setupAudioTrack()
        startPlaybackJobs()
        notifyPlaybackState(true)
        if (activeBackend?.id == TtsEngineId.QWEN3_TTS) {
            startQwenProducer(generation.get())
        }
        enqueue(sentences, temperature, diffusionSteps, keepChannelOpen)
    }

    fun enqueue(
        sentences: List<String>,
        temperature: Float = this.temperature,
        diffusionSteps: Int = this.diffusionSteps,
        keepChannelOpen: Boolean = false,
    ) {
        if (!initialized || sentences.isEmpty()) return
        if (!narrating) {
            narrate(sentences, temperature, diffusionSteps, keepChannelOpen)
            return
        }
        if (keepChannelOpen) this.keepChannelOpen = true
        this.temperature = temperature
        this.diffusionSteps = diffusionSteps.coerceAtLeast(1)
        if (activeBackend?.id == TtsEngineId.QWEN3_TTS) {
            val request = QwenRequest(
                sentences = sentences.toList(),
                temperature = this.temperature,
                diffusionSteps = this.diffusionSteps,
                closeAfter = !keepChannelOpen,
            )
            // Keep the bounded FIFO queue, but never make the caller (usually
            // the main thread) wait for model generation when it is full.
            // Capture the channel and generation so a late submission cannot
            // enter a replacement narration after flushPending()/stop().
            val targetChannel = qwenRequests
            val expectedGeneration = generation.get()
            qwenSynthesisScope.launch {
                if (!narrating || generation.get() != expectedGeneration) return@launch
                runCatching { targetChannel.send(request) }
                    .onFailure { Log.d(TAG, "Qwen request discarded after cancellation") }
            }
            return
        }
        val expectedGeneration = generation.get()
        activeProducers.incrementAndGet()
        val job = synthesisScope.launch {
            val currentJob = coroutineContext[Job]!!
            producerJobs.add(currentJob)
            try {
                // Pocket-TTS deliberately retains its existing one-sentence
                // path and exact sentence-to-buffer mapping.
                for (original in sentences) {
                    if (!isActive || !narrating ||
                        generation.get() != expectedGeneration
                    ) break
                    synthesizeSentence(original, expectedGeneration)
                }
            } catch (error: Throwable) {
                if (narrating && generation.get() == expectedGeneration) {
                    Log.e(TAG, "TTS producer failed", error)
                }
            } finally {
                producerJobs.remove(currentJob)
                // stop()/flushPending() invalidates this producer generation
                // and resets the count for the replacement queue. An old job
                // must never decrement the new generation's producer count.
                if (generation.get() == expectedGeneration) {
                    activeProducers.updateAndGet { value -> (value - 1).coerceAtLeast(0) }
                    closeChannelWhenIdle()
                }
            }
        }
        producerJobs.add(job)
    }

    /** One Qwen worker owns the model and consumes all enqueues in FIFO order. */
    private fun startQwenProducer(expectedGeneration: Int) {
        activeProducers.incrementAndGet()
        val job = qwenSynthesisScope.launch {
            val currentJob = coroutineContext[Job]!!
            producerJobs.add(currentJob)
            try {
                for (request in qwenRequests) {
                    if (!isActive || !narrating || generation.get() != expectedGeneration) break
                    val prepared = request.sentences.mapNotNull(::prepareQwenSentence)
                    val chunker = QwenNarrationChunker(
                        prepared,
                        initialSecondsPerCharacter = qwenSecondsPerCharacter,
                        talkerCacheSlots = (activeBackend as? QwenTtsBackend)
                            ?.talkerCacheSlots()
                            ?: QwenNarrationChunker.DEFAULT_TALKER_CACHE_SLOTS,
                    )
                    while (isActive && narrating && generation.get() == expectedGeneration) {
                        val chunk = chunker.nextChunk() ?: break
                        val diagnostics = synthesizeQwenChunk(
                            chunk,
                            expectedGeneration,
                            request.temperature,
                            request.diffusionSteps,
                        )
                        val hitFrameLimit =
                            diagnostics.metadata["hit_frame_limit"] == "true"
                        chunker.observe(
                            chunk,
                            diagnostics.audioFrames,
                            SAMPLE_RATE,
                            completedNaturally = !hitFrameLimit,
                        )
                        qwenSecondsPerCharacter = chunker.secondsPerCharacter
                        Log.i(
                            TAG,
                            "QWEN_CHUNK cache_slots=${(activeBackend as? QwenTtsBackend)
                                ?.talkerCacheSlots()} sentences=${chunk.sentences.size} " +
                                "text_chars=${chunk.text.length} estimated_s=${formatMetric(
                                    chunk.estimatedSeconds)} actual_s=${formatMetric(
                                    diagnostics.audioFrames / SAMPLE_RATE.toDouble())} " +
                                "seconds_per_character=${formatMetric(
                                    chunker.secondsPerCharacter)} " +
                                "hit_frame_limit=$hitFrameLimit",
                        )
                    }
                    if (request.closeAfter && !keepChannelOpen) {
                        keepChannelOpen = false
                        qwenRequests.close()
                    }
                }
            } catch (error: Throwable) {
                if (narrating && generation.get() == expectedGeneration) {
                    Log.e(TAG, "Qwen TTS producer failed", error)
                }
            } finally {
                producerJobs.remove(currentJob)
                if (generation.get() == expectedGeneration) {
                    activeProducers.updateAndGet { value -> (value - 1).coerceAtLeast(0) }
                    closeChannelWhenIdle()
                }
            }
        }
        producerJobs.add(job)
    }

    private suspend fun synthesizeSentence(original: String, expectedGeneration: Int) {
        val backend = activeBackend ?: return
        val trimmed = original.trim()
        if (trimmed.isEmpty()) return
        val processed = TtsTextProcessor.stripUnspokenCharacters(
            TtsTextProcessor.preprocessText(trimmed),
        )
        if (processed.isBlank()) return
        var first = true
        backend.synthesize(
            text = processed,
            options = TtsSynthesisOptions(
                language = "english",
                temperature = temperature,
                diffusionSteps = diffusionSteps,
            ),
            sink = TtsPcmSink { pcm ->
                if (!narrating || generation.get() != expectedGeneration) return@TtsPcmSink false
                val segment = if (first) {
                    first = false
                    AudioSegment(
                        pcm,
                        listOf(SentenceMarker(processed, original, 0L)),
                        expectedGeneration,
                    )
                } else {
                    AudioSegment(pcm, generation = expectedGeneration)
                }
                channel.trySendBlocking(segment).isSuccess && narrating &&
                    generation.get() == expectedGeneration
            },
        ).getOrThrow()
    }

    private fun prepareQwenSentence(original: String): QwenNarrationChunker.Sentence? {
        val trimmed = original.trim()
        if (trimmed.isEmpty()) return null
        val processed = TtsTextProcessor.stripUnspokenCharacters(
            TtsTextProcessor.preprocessText(trimmed),
        )
        return processed.takeIf(String::isNotBlank)?.let {
            QwenNarrationChunker.Sentence(original = original, processed = it)
        }
    }

    private suspend fun synthesizeQwenChunk(
        chunk: QwenNarrationChunker.Chunk,
        expectedGeneration: Int,
        temperature: Float,
        diffusionSteps: Int,
    ): TtsSynthesisDiagnostics {
        val backend = activeBackend ?: error("Qwen3-TTS backend is not active")
        val sentenceStarts = chunk.sentenceStartFrames(SAMPLE_RATE)
        var emittedFrames = 0L
        var nextMarker = 0
        val diagnostics = backend.synthesize(
            text = chunk.text,
            options = TtsSynthesisOptions(
                language = "english",
                temperature = temperature,
                diffusionSteps = diffusionSteps,
                maxAudioFrames = chunk.maxAudioFrames,
            ),
            sink = TtsPcmSink { pcm ->
                if (!narrating || generation.get() != expectedGeneration) {
                    return@TtsPcmSink false
                }
                val segmentFrames = pcm.size / PCM_BYTES_PER_FRAME.toLong()
                val segmentEnd = emittedFrames + segmentFrames
                val markers = ArrayList<SentenceMarker>()
                while (nextMarker < chunk.sentences.size &&
                    sentenceStarts[nextMarker] < segmentEnd
                ) {
                    val sentence = chunk.sentences[nextMarker]
                    if (sentence.emitMarker) {
                        markers += SentenceMarker(
                            processed = sentence.processed,
                            original = sentence.original,
                            frameOffset = (sentenceStarts[nextMarker] - emittedFrames)
                                .coerceIn(0L, segmentFrames.coerceAtLeast(1L) - 1L),
                        )
                    }
                    nextMarker++
                }
                emittedFrames = segmentEnd
                channel.trySendBlocking(
                    AudioSegment(pcm, markers, expectedGeneration),
                ).isSuccess &&
                    narrating && generation.get() == expectedGeneration
            },
        ).getOrThrow()

        // An unexpectedly short generation can end before an estimated marker.
        // Preserve reader queue identity by placing any remaining markers at the
        // end instead of dropping their callbacks entirely.
        if (nextMarker < chunk.sentences.size && narrating &&
            generation.get() == expectedGeneration
        ) {
            val remaining = chunk.sentences.subList(nextMarker, chunk.sentences.size)
                .filter { it.emitMarker }
                .map { SentenceMarker(it.processed, it.original, 0L) }
            channel.trySendBlocking(
                AudioSegment(ByteArray(0), remaining, expectedGeneration),
            )
        }
        return diagnostics
    }

    fun synthesizeAudioChunk(
        text: String,
        temperature: Float = 0.7f,
        diffusionSteps: Int = 1,
        maxAudioFrames: Int? = null,
    ): ByteArray {
        val backend = activeBackend ?: return ByteArray(0)
        val dispatcher = if (backend.id == TtsEngineId.QWEN3_TTS) {
            qwenSynthesisDispatcher
        } else {
            Dispatchers.Default
        }
        return runBlocking(dispatcher) {
            val output = ByteArrayOutputStream()
            backend.synthesize(
                text,
                TtsSynthesisOptions(
                    "english",
                    temperature,
                    diffusionSteps.coerceAtLeast(1),
                    maxAudioFrames,
                ),
                TtsPcmSink { pcm -> output.write(pcm); true },
            ).getOrElse {
                Log.e(TAG, "One-shot synthesis failed", it)
                return@runBlocking ByteArray(0)
            }
            output.toByteArray()
        }
    }

    private fun setupAudioTrack() {
        try { audioTrack?.release() } catch (_: Throwable) { }
        val min = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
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
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(min, SAMPLE_RATE * 3))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        applyPlaybackRate()
        audioTrack?.play()
    }

    private fun applyPlaybackRate() {
        val variantRate = if (activeBackend?.id == TtsEngineId.QWEN3_TTS) {
            activeVoice?.effectivePlaybackRate ?: 1f
        } else {
            // Pocket speed variants are encoded in their prepared embeddings.
            1f
        }
        val effectiveRate = effectivePlaybackSpeed(variantRate, playbackSpeed)
        try {
            audioTrack?.playbackParams = PlaybackParams()
                .setSpeed(effectiveRate)
                .setPitch(1f)
        } catch (error: Throwable) {
            Log.w(
                TAG,
                "Could not apply TTS playback speed " +
                    "variant=$variantRate slider=$playbackSpeed effective=$effectiveRate",
                error,
            )
        }
    }

    private fun startPlaybackJobs() {
        bytesWritten = 0L
        metadata.clear()
        var pending: SentenceMetadata? = null
        val baseline = audioTrack?.let(::presentedFrame) ?: 0L
        playbackJob = playbackScope.launch {
            try {
                for (segment in channel) {
                    if (!narrating) break
                    // A blocked send can wake after flushPending() drains the
                    // channel. Never play PCM from an older generation.
                    if (segment.generation != generation.get()) continue
                    val start = bytesWritten / 2
                    val end = start + segment.pcm.size / 2L
                    for (marker in segment.markers) {
                        val markerFrame = (start + marker.frameOffset).coerceIn(start, end)
                        pending?.endFrame = markerFrame
                        pending = SentenceMetadata(
                            marker.processed,
                            marker.original,
                            markerFrame,
                            markerFrame,
                        ).also(metadata::add)
                    }
                    pending?.endFrame = end
                    if (audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) audioTrack?.play()
                    audioTrack?.write(segment.pcm, 0, segment.pcm.size)
                    bytesWritten += segment.pcm.size
                }
                while (narrating) {
                    if (paused) {
                        delay(100)
                        continue
                    }
                    val head = (audioTrack?.let(::presentedFrame) ?: 0L) - baseline
                    if (head * 2 >= bytesWritten) break
                    delay(50)
                }
                if (narrating) {
                    narrating = false
                    notifyPlaybackState(false)
                    fireNarrationComplete()
                }
            } catch (error: Throwable) {
                if (narrating) Log.w(TAG, "TTS playback ended", error)
            }
        }
        trackingJob = trackingScope.launch {
            while (isActive && narrating) {
                if (!paused) {
                    val head = (audioTrack?.let(::presentedFrame) ?: 0L) - baseline
                    val iterator = metadata.iterator()
                    while (iterator.hasNext()) {
                        val item = iterator.next()
                        when {
                            head >= item.endFrame -> {
                                if (!item.notified) {
                                    item.notified = true
                                    fireSentenceStarted(item.processed, item.original)
                                }
                                metadata.remove(item)
                            }
                            head >= item.startFrame -> {
                                if (!item.notified) {
                                    item.notified = true
                                    fireSentenceStarted(item.processed, item.original)
                                }
                                break
                            }
                            else -> break
                        }
                    }
                }
                delay(30)
            }
        }
    }

    private fun presentedFrame(track: AudioTrack): Long = try {
        if (track.getTimestamp(timestamp)) {
            timestamp.framePosition +
                (System.nanoTime() - timestamp.nanoTime).coerceAtLeast(0L) *
                SAMPLE_RATE / 1_000_000_000L
        } else {
            track.playbackHeadPosition.toLong()
        }
    } catch (_: Throwable) {
        track.playbackHeadPosition.toLong()
    }

    fun pause() {
        if (!narrating) return
        paused = true
        try { audioTrack?.pause() } catch (_: Throwable) { }
        notifyPlaybackState(false)
    }

    fun resume() {
        if (!narrating || !paused) return
        paused = false
        try { audioTrack?.play() } catch (_: Throwable) { }
        notifyPlaybackState(true)
    }

    fun stop() {
        val wasNarrating = narrating
        narrating = false
        paused = false
        keepChannelOpen = false
        generation.incrementAndGet()
        activeBackend?.cancel()
        try { qwenRequests.close() } catch (_: Throwable) { }
        try { channel.close() } catch (_: Throwable) { }
        synchronized(producerJobs) {
            producerJobs.forEach(Job::cancel)
            producerJobs.clear()
        }
        activeProducers.set(0)
        seamlessHolds.set(0)
        playbackJob?.cancel()
        trackingJob?.cancel()
        playbackJob = null
        trackingJob = null
        metadata.clear()
        bytesWritten = 0L
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
        } catch (_: Throwable) { }
        if (wasNarrating) notifyPlaybackState(false)
    }

    fun finishNarration() {
        keepChannelOpen = false
        closeChannelWhenIdle()
    }

    fun prepareForSeamlessSwitch() {
        seamlessHolds.incrementAndGet()
    }

    fun finalizeSeamlessSwitch() {
        seamlessHolds.updateAndGet { value -> (value - 1).coerceAtLeast(0) }
        closeChannelWhenIdle()
    }

    fun flushPending() {
        generation.incrementAndGet()
        activeBackend?.cancel()
        try { qwenRequests.close() } catch (_: Throwable) { }
        synchronized(producerJobs) {
            producerJobs.forEach(Job::cancel)
            producerJobs.clear()
        }
        activeProducers.set(0)
        while (channel.tryReceive().isSuccess) { }
        if (narrating && activeBackend?.id == TtsEngineId.QWEN3_TTS) {
            qwenRequests = Channel(QWEN_REQUEST_QUEUE_DEPTH)
            startQwenProducer(generation.get())
        }
    }

    /** Actual Talker KV-cache slots after the selected Qwen engine is loaded. */
    fun qwenTalkerCacheSlots(): Int? =
        (activeBackend as? QwenTtsBackend)?.talkerCacheSlots()

    /** Stops and unloads Qwen so a debug model selection applies on next narration. */
    fun reloadQwenForDebugProfile() {
        if (!BuildConfig.DEBUG) return
        stop()
        backends.getValue(TtsEngineId.QWEN3_TTS).close()
        if (activeBackend?.id == TtsEngineId.QWEN3_TTS) {
            activeBackend = null
            activeVoice = null
            initialized = false
        }
    }

    private fun closeChannelWhenIdle() {
        if (activeBackend?.id == TtsEngineId.QWEN3_TTS && !keepChannelOpen) {
            qwenRequests.close()
        }
        if (activeProducers.get() == 0 && seamlessHolds.get() == 0 &&
            narrating && !keepChannelOpen
        ) {
            channel.close()
        }
    }

    fun getSentencesInHardwareBuffer(): List<String> = metadata.map { it.original }

    fun release() {
        stop()
        activeBackend?.close()
        activeBackend = null
        activeVoice = null
        initialized = false
        try { audioTrack?.release() } catch (_: Throwable) { }
        audioTrack = null
        playbackExecutor.shutdown()
        trackingExecutor.shutdown()
        qwenSynthesisExecutor.shutdown()
    }

    companion object {
        private const val TAG = "TtsNarrationManager"
        const val PREFERENCE_KEY = "tts_engine"
        const val PLAYBACK_SPEED_PREFERENCE_KEY = "tts_playback_speed"
        const val MIN_PLAYBACK_SPEED = 0.5f
        const val MAX_PLAYBACK_SPEED = 2f
        private const val SAMPLE_RATE = 24_000
        private const val PCM_BYTES_PER_FRAME = 2
        private const val QUEUE_DEPTH = 10
        private const val QWEN_REQUEST_QUEUE_DEPTH = 4

        private fun formatMetric(value: Double): String =
            java.lang.String.format(java.util.Locale.US, "%.3f", value)

        internal fun normalizePlaybackSpeed(speed: Float): Float =
            if (speed.isFinite()) {
                speed.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
            } else {
                1f
            }

        internal fun effectivePlaybackSpeed(variantRate: Float, sliderRate: Float): Float =
            (variantRate * sliderRate).coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)

        @Volatile private var instance: TtsNarrationManager? = null

        fun getInstance(context: Context): TtsNarrationManager = instance ?: synchronized(this) {
            instance ?: TtsNarrationManager(context).also { instance = it }
        }
    }
}
