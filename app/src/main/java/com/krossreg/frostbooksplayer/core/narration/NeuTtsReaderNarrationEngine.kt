package com.krossreg.frostbooksplayer.core.narration

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.neuphonic.neutts.NeuTtsAssetState
import com.neuphonic.neutts.NeuTtsAssetRepository
import com.neuphonic.neutts.NeuTtsManager
import com.neuphonic.neutts.NeuTtsReferenceProfile
import com.neuphonic.neutts.NeuTtsRequest
import com.neuphonic.neutts.NeuTtsSpeaker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

class NeuTtsReaderNarrationEngine private constructor(context: Context) : ReaderNarrationEngine {
    private val appContext = context.applicationContext
    private val manager = NeuTtsManager.getInstance(appContext)
    private val assets = NeuTtsAssetRepository(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val startMutex = Mutex()
    private val listeners = CopyOnWriteArraySet<ReaderNarrationListener>()
    private val listenerHandler = Handler(Looper.getMainLooper())
    private val stateMutable = MutableStateFlow<ReaderNarrationState>(ReaderNarrationState.Idle)
    private val stopRequested = AtomicBoolean(false)
    private val queuedFrames = AtomicLong(0L)
    private val playedFrames = AtomicLong(0L)

    @Volatile private var active = false
    @Volatile private var playing = false
    @Volatile private var paused = false
    @Volatile private var speaker = NeuTtsSpeaker.EMILY
    @Volatile private var itemChannel: Channel<ReaderNarrationSegment>? = null
    @Volatile private var pcmChannel: Channel<PcmPacket>? = null
    @Volatile private var generationJob: Job? = null
    @Volatile private var playbackJob: Job? = null
    @Volatile private var audioTrack: AudioTrack? = null

    override val state: StateFlow<ReaderNarrationState> = stateMutable.asStateFlow()
    override val isNarrating: Boolean get() = active
    override val isPlaying: Boolean get() = playing
    override val bufferedAudioMs: Long
        get() = ((queuedFrames.get() - playedFrames.get()).coerceAtLeast(0L) * 1_000L) / SAMPLE_RATE

    override suspend fun start(segments: List<ReaderNarrationSegment>, speaker: NeuTtsSpeaker) {
        require(segments.isNotEmpty()) { "No NeuTTS narration segments were provided" }
        startMutex.withLock {
            val oldJobs = listOfNotNull(generationJob, playbackJob)
            stop()
            oldJobs.joinAll()
            stateMutable.value = ReaderNarrationState.Loading
            val verified = assets.verify()
            val paths = (verified as? NeuTtsAssetState.Ready)?.paths
                ?: throw IllegalStateException("Download and verify the NeuTTS model and codec first")
            manager.load(paths)

            this.speaker = speaker
            stopRequested.set(false)
            queuedFrames.set(0L)
            playedFrames.set(0L)
            paused = false
            active = true
            playing = false
            val items = Channel<ReaderNarrationSegment>(Channel.UNLIMITED)
            val pcm = Channel<PcmPacket>(PCM_QUEUE_CHUNKS)
            itemChannel = items
            pcmChannel = pcm
            segments.forEach { items.trySend(it).getOrThrow() }
            stateMutable.value = ReaderNarrationState.Buffering(0L)
            Log.i(TAG, "start segments=${segments.size} speaker=$speaker prebufferSeconds=$PREBUFFER_SECONDS")
            playbackJob = scope.launch(Dispatchers.IO) { consumePcm(pcm) }
            generationJob = scope.launch { generate(items, pcm) }
        }
    }

    override fun enqueue(segments: List<ReaderNarrationSegment>) {
        if (!active || segments.isEmpty()) return
        val channel = itemChannel ?: return
        segments.forEach { segment ->
            if (channel.trySend(segment).isFailure) {
                fail("NeuTTS narration queue is closed")
                return
            }
        }
    }

    override fun finishNarration() {
        itemChannel?.close()
    }

    override fun pause() {
        if (!active || paused) return
        paused = true
        audioTrack?.pause()
        playing = false
        stateMutable.value = ReaderNarrationState.Paused
        notifyListeners { it.onPlaybackStateChanged(false) }
    }

    override fun resume() {
        if (!active || !paused) return
        paused = false
        audioTrack?.play()
        playing = audioTrack != null
        stateMutable.value = if (playing) ReaderNarrationState.Playing(bufferedAudioMs) else ReaderNarrationState.Buffering(bufferedAudioMs)
        if (playing) notifyListeners { it.onPlaybackStateChanged(true) }
    }

    override fun stop() {
        if (!active && generationJob == null && playbackJob == null) return
        stopRequested.set(true)
        active = false
        playing = false
        paused = false
        manager.cancel()
        itemChannel?.cancel()
        pcmChannel?.cancel()
        generationJob?.cancel()
        playbackJob?.cancel()
        generationJob = null
        playbackJob = null
        itemChannel = null
        pcmChannel = null
        releaseTrack()
        stateMutable.value = ReaderNarrationState.Idle
        notifyListeners { it.onPlaybackStateChanged(false) }
    }

    override suspend fun unload() {
        val jobs = listOfNotNull(generationJob, playbackJob)
        stop()
        jobs.joinAll()
        manager.unload()
    }

    override fun addListener(listener: ReaderNarrationListener) { listeners += listener }
    override fun removeListener(listener: ReaderNarrationListener) { listeners -= listener }

    private suspend fun generate(
        items: Channel<ReaderNarrationSegment>,
        pcm: Channel<PcmPacket>,
    ) {
        try {
            for (segment in items) {
                if (stopRequested.get()) break
                val pendingTails = ArrayDeque<ByteArray>(2)
                var trimmedTailBytes = 0
                var leadingSilenceSamplesRemaining = NeuTtsPcmBoundary.LEADING_SILENCE_SAMPLES

                fun sendPacket(packet: PcmPacket): Boolean {
                    if (stopRequested.get()) return false
                    val immediate = pcm.trySend(packet)
                    if (immediate.isFailure) runBlocking { pcm.send(packet) }
                    return true
                }

                fun queuePcm(bytes: ByteArray, boundarySilence: Boolean = false): Boolean {
                    if (stopRequested.get()) return false
                    if (!sendPacket(PcmPacket(segment, bytes, boundarySilence = boundarySilence))) return false
                    // Count only PCM accepted by the playback queue. This is ready audio, not
                    // merely codec output still trapped inside an unfinished synthesis batch.
                    queuedFrames.addAndGet(bytes.size.toLong() / BYTES_PER_FRAME)
                    stateMutable.value = if (playing) {
                        ReaderNarrationState.Playing(bufferedAudioMs)
                    } else {
                        ReaderNarrationState.Buffering(bufferedAudioMs)
                    }
                    return true
                }

                val result = manager.synthesize(
                    NeuTtsRequest(
                        text = NeuTtsReaderText.withoutTerminalStop(segment.text),
                        speaker = speaker,
                        emotion = segment.emotion,
                        temperature = 1f,
                        topK = 50,
                        threads = 4,
                        codecFramesPerChunk = 25,
                        referenceProfile = NeuTtsReferenceProfile.SHORT,
                    ),
                ) { bytes ->
                    if (stopRequested.get()) return@synthesize false
                    val silenceSamples = leadingSilenceSamplesRemaining.coerceAtMost(bytes.size / BYTES_PER_FRAME)
                    val boundarySafeBytes = NeuTtsPcmBoundary.replaceLeadingWithSilence(bytes, silenceSamples)
                    leadingSilenceSamplesRemaining -= silenceSamples
                    pendingTails.addLast(boundarySafeBytes)
                    // Keep enough final PCM to catch a click emitted just before a tiny final
                    // codec callback. Earlier chunks can continue streaming immediately.
                    pendingTails.size <= FINAL_PCM_CHUNKS_TO_PROCESS || queuePcm(pendingTails.removeFirst())
                }
                if (pendingTails.isNotEmpty()) {
                    val tailBytes = pendingTails.sumOf { it.size }
                    val tail = ByteArray(tailBytes)
                    var offset = 0
                    pendingTails.forEach { chunk ->
                        chunk.copyInto(tail, destinationOffset = offset)
                        offset += chunk.size
                    }
                    val trimmed = NeuTtsPcmBoundary.trimTrailingSilence(tail)
                    trimmedTailBytes = tail.size - trimmed.size
                    if (trimmed.isNotEmpty()) queuePcm(trimmed)
                }
                if (!stopRequested.get() && segment.pauseAfterMs > 0) {
                    queuePcm(
                        bytes = ByteArray(segment.pauseAfterMs * BYTES_PER_MILLISECOND),
                        boundarySilence = true,
                    )
                }
                if (!stopRequested.get()) sendPacket(
                    PcmPacket(segment = segment, bytes = ByteArray(0), endOfSegment = true),
                )
                Log.i(
                    TAG,
                    "segment=${segment.id} emotion=${segment.emotion} chars=${segment.text.length} " +
                        "audioMs=${result.audioDurationMs} firstAudioMs=${result.firstAudioMs} " +
                        "computeRtf=${result.computeRealTimeFactor} trimmedTailMs=${trimmedTailBytes / BYTES_PER_MILLISECOND}",
                )
            }
        } catch (_: CancellationException) {
            // Immediate stop is expected.
        } catch (error: Throwable) {
            if (!stopRequested.get()) fail(error.message ?: "NeuTTS synthesis failed")
        } finally {
            pcm.close()
        }
    }

    private suspend fun consumePcm(pcm: Channel<PcmPacket>) {
        val pending = ArrayDeque<PcmPacket>()
        var pendingBytes = 0L
        var started = false
        var framesWritten = 0L
        val timeline = ConcurrentLinkedQueue<TimelineEntry>()
        var monitor: Job? = null
        var currentSegment: ReaderNarrationSegment? = null
        var currentSegmentStartFrame = 0L
        var currentSegmentFrames = 0L
        try {
            val track = createTrack().also { audioTrack = it }

            fun beginSegment(segment: ReaderNarrationSegment) {
                currentSegment = segment
                currentSegmentStartFrame = framesWritten
                currentSegmentFrames = 0L
                // The first cue is known immediately, so highlighting does not wait for the
                // complete large request to finish synthesizing.
                segment.effectiveCues().firstOrNull()?.let { cue ->
                    timeline.add(TimelineEntry(framesWritten, segment.forCue(cue)))
                }
            }

            fun finishSegment(segment: ReaderNarrationSegment) {
                val cues = segment.effectiveCues()
                val weights = cues.map { cue -> wordCount(cue.text).coerceAtLeast(1) }
                val totalWeight = weights.sum().coerceAtLeast(1)
                var elapsedWeight = 0L
                cues.forEachIndexed { index, cue ->
                    if (index > 0) {
                        val cueFrame = currentSegmentStartFrame + currentSegmentFrames * elapsedWeight / totalWeight
                        timeline.add(TimelineEntry(cueFrame, segment.forCue(cue)))
                    }
                    elapsedWeight += weights[index]
                }
                currentSegment = null
                currentSegmentFrames = 0L
            }

            fun writePacket(packet: PcmPacket) {
                val current = currentSegment
                if (current == null) {
                    beginSegment(packet.segment)
                } else if (current.id != packet.segment.id) {
                    throw IllegalStateException("NeuTTS PCM segment changed before its end marker")
                }
                if (packet.bytes.isNotEmpty()) {
                    val written = write(track, packet.bytes)
                    framesWritten += written
                    if (!packet.boundarySilence) currentSegmentFrames += written
                }
                if (packet.endOfSegment) finishSegment(packet.segment)
            }

            suspend fun startPlayback() {
                if (started || pending.isEmpty() || stopRequested.get()) return
                started = true
                // Prime AudioTrack before play() so playback cannot underrun at frame zero.
                var prerollFrames = 0L
                while (pending.isNotEmpty() && prerollFrames < TRACK_PREROLL_FRAMES) {
                    val packet = pending.removeFirst()
                    pendingBytes -= packet.bytes.size
                    val before = framesWritten
                    writePacket(packet)
                    prerollFrames += framesWritten - before
                }
                track.play()
                playing = true
                stateMutable.value = ReaderNarrationState.Playing(bufferedAudioMs)
                notifyListeners { it.onPlaybackStateChanged(true) }
                monitor = scope.launch {
                    while (active && !stopRequested.get()) {
                        val head = track.playbackHeadPosition.toLong() and 0xffffffffL
                        playedFrames.set(head)
                        while (timeline.peek()?.startFrame?.let { it <= head } == true) {
                            val entry = timeline.poll() ?: break
                            notifyListeners { it.onSegmentStarted(entry.segment) }
                        }
                        stateMutable.value = if (paused) ReaderNarrationState.Paused else ReaderNarrationState.Playing(bufferedAudioMs)
                        delay(25)
                    }
                }
                while (pending.isNotEmpty() && !stopRequested.get()) {
                    val packet = pending.removeFirst()
                    pendingBytes -= packet.bytes.size
                    writePacket(packet)
                }
            }

            for (packet in pcm) {
                if (stopRequested.get()) break
                if (!started) {
                    pending.addLast(packet)
                    pendingBytes += packet.bytes.size
                    if (pendingBytes >= PREBUFFER_BYTES) startPlayback()
                } else {
                    writePacket(packet)
                }
            }
            if (!started && pending.isNotEmpty()) startPlayback()
            if (started && !stopRequested.get()) {
                var lastHead = playedFrames.get()
                var stalledSince = System.currentTimeMillis()
                while (!stopRequested.get() && playedFrames.get() < framesWritten) {
                    val head = playedFrames.get()
                    if (paused || head != lastHead) {
                        lastHead = head
                        stalledSince = System.currentTimeMillis()
                    } else if (System.currentTimeMillis() - stalledSince >= DRAIN_STALL_TIMEOUT_MS) {
                        throw IllegalStateException("NeuTTS AudioTrack stopped advancing while draining")
                    }
                    delay(20)
                }
            }
            monitor?.cancel()
            if (!stopRequested.get()) complete()
        } catch (_: CancellationException) {
            // Immediate stop is expected.
        } catch (error: Throwable) {
            if (!stopRequested.get()) fail(error.message ?: "NeuTTS audio playback failed")
        } finally {
            monitor?.cancel()
            releaseTrack()
        }
    }

    private fun write(track: AudioTrack, bytes: ByteArray): Long {
        var offset = 0
        while (offset < bytes.size && !stopRequested.get()) {
            val written = track.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_BLOCKING)
            if (written < 0) throw IllegalStateException("AudioTrack write failed: $written")
            offset += written
        }
        return offset.toLong() / BYTES_PER_FRAME
    }

    private fun createTrack(): AudioTrack {
        val minimum = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufferBytes = max(minimum * 2, SAMPLE_RATE * BYTES_PER_FRAME * 2)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferBytes)
            .setSessionId(AudioManager.AUDIO_SESSION_ID_GENERATE)
            .build()
    }

    @Synchronized
    private fun releaseTrack() {
        val track = audioTrack ?: return
        audioTrack = null
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.release() }
    }

    private fun complete() {
        active = false
        playing = false
        itemChannel = null
        pcmChannel = null
        generationJob = null
        playbackJob = null
        stateMutable.value = ReaderNarrationState.Idle
        notifyListeners { listener ->
            listener.onPlaybackStateChanged(false)
            listener.onNarrationComplete()
        }
    }

    private fun fail(message: String) {
        stopRequested.set(true)
        active = false
        playing = false
        itemChannel?.cancel()
        stateMutable.value = ReaderNarrationState.Failed(message)
        notifyListeners { listener ->
            listener.onPlaybackStateChanged(false)
            listener.onFailure(message)
        }
    }

    /** Reader and Media3 consumers are UI-owned, so callbacks always cross onto main. */
    private fun notifyListeners(callback: (ReaderNarrationListener) -> Unit) {
        val snapshot = listeners.toList()
        val notify = Runnable {
            snapshot.forEach { listener ->
                runCatching { callback(listener) }
                    .onFailure { Log.e(TAG, "Reader narration listener failed", it) }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) notify.run() else listenerHandler.post(notify)
    }

    private fun ReaderNarrationSegment.effectiveCues(): List<ReaderNarrationCue> = cues.ifEmpty {
        listOf(ReaderNarrationCue(id, chapterIndex, start, end, text, paragraphId))
    }

    private fun ReaderNarrationSegment.forCue(cue: ReaderNarrationCue) = copy(
        id = cue.id,
        chapterIndex = cue.chapterIndex,
        start = cue.start,
        end = cue.end,
        text = cue.text,
        paragraphId = cue.paragraphId,
        pauseAfterMs = 0,
        cues = emptyList(),
    )

    private fun wordCount(text: String): Long = text.splitToSequence(Regex("\\s+"))
        .count { it.isNotBlank() }.toLong()

    private data class PcmPacket(
        val segment: ReaderNarrationSegment,
        val bytes: ByteArray,
        val boundarySilence: Boolean = false,
        val endOfSegment: Boolean = false,
    )
    private data class TimelineEntry(val startFrame: Long, val segment: ReaderNarrationSegment)

    companion object {
        private const val TAG = "NeuTtsReader"
        const val SAMPLE_RATE = 24_000
        private const val BYTES_PER_FRAME = 2
        const val PREBUFFER_SECONDS = 10
        private const val PREBUFFER_BYTES = SAMPLE_RATE * BYTES_PER_FRAME * PREBUFFER_SECONDS
        private const val PCM_QUEUE_CHUNKS = 48
        private const val FINAL_PCM_CHUNKS_TO_PROCESS = 2
        private const val TRACK_PREROLL_SECONDS = 2
        private const val TRACK_PREROLL_FRAMES = SAMPLE_RATE * TRACK_PREROLL_SECONDS.toLong()
        private const val BYTES_PER_MILLISECOND = SAMPLE_RATE * BYTES_PER_FRAME / 1_000
        private const val DRAIN_STALL_TIMEOUT_MS = 10_000L

        @Volatile private var instance: NeuTtsReaderNarrationEngine? = null
        fun getInstance(context: Context): NeuTtsReaderNarrationEngine = instance ?: synchronized(this) {
            instance ?: NeuTtsReaderNarrationEngine(context.applicationContext).also { instance = it }
        }
    }
}
