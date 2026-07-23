package com.neuphonic.neutts

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class NeuTtsManager private constructor(context: Context) {
    private val references = NeuTtsReferenceStore(context.applicationContext)
    private val operationMutex = Mutex()
    private val handleLock = Any()
    private val busy = AtomicBoolean(false)
    private val mutableState = MutableStateFlow<NeuTtsState>(NeuTtsState.Unloaded)

    val state: StateFlow<NeuTtsState> = mutableState.asStateFlow()

    @Volatile
    private var nativeHandle = 0L
    @Volatile
    private var modelLoadMs = 0L

    suspend fun load(paths: NeuTtsAssetPaths) {
        if (!busy.compareAndSet(false, true)) throw NeuTtsFailure.Busy()
        try {
            operationMutex.withLock {
                if (nativeHandle != 0L) return@withLock
                requireAsset(paths.gguf, NeuTtsAssets.GGUF)
                requireAsset(paths.codec, NeuTtsAssets.CODEC)
                mutableState.value = NeuTtsState.Loading
                val started = System.nanoTime()
                try {
                    val createdHandle = withContext(Dispatchers.IO) {
                        nativeCreate(
                            paths.gguf.absolutePath,
                            paths.codec.absolutePath,
                            references.nativeLibraryDir,
                        )
                    }
                    if (createdHandle == 0L) throw IllegalStateException("Native engine returned no handle")
                    synchronized(handleLock) { nativeHandle = createdHandle }
                    modelLoadMs = (System.nanoTime() - started) / 1_000_000L
                    mutableState.value = NeuTtsState.Ready(modelLoadMs)
                } catch (error: OutOfMemoryError) {
                    mutableState.value = NeuTtsState.Failed(NeuTtsFailure.OutOfMemory(error))
                    throw NeuTtsFailure.OutOfMemory(error)
                } catch (error: Throwable) {
                    val failure = NeuTtsFailure.Load(error.message ?: "Could not load NeuTTS", error)
                    mutableState.value = NeuTtsState.Failed(failure)
                    throw failure
                }
            }
        } finally {
            busy.set(false)
        }
    }

    suspend fun synthesize(request: NeuTtsRequest, sink: NeuTtsPcmSink): NeuTtsResult {
        request.validateOrThrow()
        if (!busy.compareAndSet(false, true)) throw NeuTtsFailure.Busy()
        return try {
            operationMutex.withLock {
                val handle = synchronized(handleLock) { nativeHandle }
                if (handle == 0L) throw NeuTtsFailure.Load("NeuTTS is not loaded")
                val reference = references.get(request.speaker, request.referenceProfile)
                val prompt = NeuTtsText.prompt(reference, request.text, request.emotion)
                mutableState.value = NeuTtsState.Synthesizing(
                    stage = NeuTtsStage.TOKENIZING,
                    generatedTokens = 0,
                    elapsedMs = 0,
                )
                try {
                    val progress = NeuTtsProgressSink { stage, generatedTokens, elapsedMs ->
                        val resolvedStage = NeuTtsStage.entries.getOrNull(stage) ?: return@NeuTtsProgressSink
                        mutableState.value = NeuTtsState.Synthesizing(
                            stage = resolvedStage,
                            generatedTokens = generatedTokens,
                            elapsedMs = elapsedMs,
                        )
                    }
                    val raw = withContext(Dispatchers.Default) {
                        nativeSynthesize(
                            handle = handle,
                            prompt = prompt.toByteArray(Charsets.UTF_8),
                            referenceCodes = reference.codes,
                            temperature = request.temperature,
                            topK = request.topK,
                            seed = request.seed ?: -1L,
                            threads = request.threads,
                            codecFramesPerChunk = request.codecFramesPerChunk,
                            sink = sink,
                            progress = progress,
                        )
                    }
                    val tokens = raw.getOrElse(0) { 0L }.toInt()
                    val firstAudioMs = raw.getOrElse(1) { -1L }
                    val synthesisMs = raw.getOrElse(2) { 0L }
                    val audioBytes = raw.getOrElse(3) { 0L }
                    val computeMs = raw.getOrElse(4) { synthesisMs }
                    val prefillMs = raw.getOrElse(5) { 0L }
                    val generationMs = raw.getOrElse(6) { 0L }
                    val codecMs = raw.getOrElse(7) { 0L }
                    val postprocessMs = raw.getOrElse(8) { 0L }
                    val sinkWaitMs = raw.getOrElse(9) { 0L }
                    val firstChunkBytes = raw.getOrElse(10) { 0L }
                    val audioDurationMs = audioBytes * 1_000L / BYTES_PER_SECOND
                    val firstChunkAudioMs = firstChunkBytes * 1_000L / BYTES_PER_SECOND
                    val steadyStateComputeMs = (computeMs - firstAudioMs).coerceAtLeast(0L)
                    val steadyStateAudioMs = (audioDurationMs - firstChunkAudioMs).coerceAtLeast(0L)
                    val seconds = synthesisMs / 1_000.0
                    val generationSeconds = generationMs / 1_000.0
                    val generatedAudioMs = tokens * ACOUSTIC_FRAME_MS.toLong()
                    NeuTtsResult(
                        acousticTokenCount = tokens,
                        modelLoadMs = modelLoadMs,
                        firstAudioMs = firstAudioMs,
                        synthesisMs = synthesisMs,
                        computeMs = computeMs,
                        prefillMs = prefillMs,
                        generationMs = generationMs,
                        codecMs = codecMs,
                        postprocessMs = postprocessMs,
                        sinkWaitMs = sinkWaitMs,
                        audioDurationMs = audioDurationMs,
                        firstChunkAudioMs = firstChunkAudioMs,
                        steadyStateComputeMs = steadyStateComputeMs,
                        steadyStateAudioMs = steadyStateAudioMs,
                        tokensPerSecond = if (seconds > 0) tokens / seconds else 0.0,
                        generationTokensPerSecond = if (generationSeconds > 0) {
                            tokens / generationSeconds
                        } else 0.0,
                        realTimeFactor = if (audioDurationMs > 0) {
                            synthesisMs.toDouble() / audioDurationMs
                        } else {
                            Double.NaN
                        },
                        computeRealTimeFactor = if (audioDurationMs > 0) {
                            computeMs.toDouble() / audioDurationMs
                        } else {
                            Double.NaN
                        },
                        generationRealTimeFactor = if (generatedAudioMs > 0) {
                            generationMs.toDouble() / generatedAudioMs
                        } else {
                            Double.NaN
                        },
                        steadyStateRealTimeFactor = if (steadyStateAudioMs > 0) {
                            steadyStateComputeMs.toDouble() / steadyStateAudioMs
                        } else {
                            Double.NaN
                        },
                    ).also { mutableState.value = NeuTtsState.Ready(modelLoadMs) }
                } catch (cancelled: CancellationException) {
                    val failure = NeuTtsFailure.Cancelled()
                    mutableState.value = NeuTtsState.Ready(modelLoadMs)
                    throw failure
                } catch (failure: NeuTtsFailure) {
                    mutableState.value = NeuTtsState.Failed(failure)
                    throw failure
                } catch (error: OutOfMemoryError) {
                    val failure = NeuTtsFailure.OutOfMemory(error)
                    mutableState.value = NeuTtsState.Failed(failure)
                    throw failure
                } catch (error: Throwable) {
                    if (error is java.util.concurrent.CancellationException) {
                        mutableState.value = NeuTtsState.Ready(modelLoadMs)
                        throw NeuTtsFailure.Cancelled()
                    }
                    val failure = NeuTtsFailure.Inference(
                        error.message ?: "NeuTTS synthesis failed",
                        error,
                    )
                    mutableState.value = NeuTtsState.Failed(failure)
                    throw failure
                }
            }
        } finally {
            busy.set(false)
        }
    }

    fun cancel() {
        synchronized(handleLock) {
            if (nativeHandle != 0L) {
                mutableState.value = NeuTtsState.Cancelling
                nativeCancel(nativeHandle)
            }
        }
    }

    suspend fun unload() {
        cancel()
        operationMutex.withLock {
            val handle = synchronized(handleLock) {
                nativeHandle.also { nativeHandle = 0L }
            }
            modelLoadMs = 0L
            if (handle != 0L) withContext(Dispatchers.Default) { nativeDestroy(handle) }
            mutableState.value = NeuTtsState.Unloaded
        }
    }

    suspend fun close() = unload()

    private fun requireAsset(file: File, spec: NeuTtsAssetSpec) {
        if (!file.isFile || file.length() != spec.size) {
            throw NeuTtsFailure.MissingAssets("Missing or incomplete ${spec.fileName}")
        }
    }

    private external fun nativeCreate(
        ggufPath: String,
        codecPath: String,
        nativeLibraryDir: String,
    ): Long
    private external fun nativeSynthesize(
        handle: Long,
        prompt: ByteArray,
        referenceCodes: IntArray,
        temperature: Float,
        topK: Int,
        seed: Long,
        threads: Int,
        codecFramesPerChunk: Int,
        sink: NeuTtsPcmSink,
        progress: NeuTtsProgressSink,
    ): LongArray
    private external fun nativeCancel(handle: Long)
    private external fun nativeDestroy(handle: Long)

    companion object {
        const val SAMPLE_RATE = 24_000
        const val MAX_TEXT_LENGTH = 500
        private const val BYTES_PER_SECOND = SAMPLE_RATE * 2L
        private const val ACOUSTIC_FRAME_MS = 20

        @Volatile
        private var instance: NeuTtsManager? = null

        fun getInstance(context: Context): NeuTtsManager = instance ?: synchronized(this) {
            instance ?: NeuTtsManager(context.applicationContext).also { instance = it }
        }

        init {
            System.loadLibrary("onnxruntime")
            System.loadLibrary("neutts_engine")
        }
    }
}
