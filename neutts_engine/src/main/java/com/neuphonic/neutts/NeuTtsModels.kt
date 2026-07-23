package com.neuphonic.neutts

enum class NeuTtsSpeaker(val assetId: String, val displayName: String) {
    EMILY("emily", "Emily"),
    PAUL("paul", "Paul"),
    SOPHIE("sophie", "Sophie"),
    STEVEN("steven", "Steven"),
}

enum class NeuTtsEmotion(val promptToken: String?) {
    ANGRY("<|ANGRY|>"),
    DISGUSTED("<|DISGUSTED|>"),
    FEARFUL("<|FEARFUL|>"),
    HAPPY("<|HAPPY|>"),
    NEUTRAL(null),
    SAD("<|SAD|>"),
    SURPRISED("<|SURPRISED|>"),
}

enum class NeuTtsReferenceProfile(val displayName: String) {
    SHORT("Short — faster startup"),
    FULL("Full — maximum conditioning"),
}

data class NeuTtsRequest(
    val text: String,
    val speaker: NeuTtsSpeaker = NeuTtsSpeaker.EMILY,
    val emotion: NeuTtsEmotion = NeuTtsEmotion.NEUTRAL,
    val temperature: Float = 1f,
    val topK: Int = 50,
    val seed: Long? = null,
    val threads: Int = 4,
    val codecFramesPerChunk: Int = 25,
    val referenceProfile: NeuTtsReferenceProfile = NeuTtsReferenceProfile.SHORT,
)

data class NeuTtsResult(
    val acousticTokenCount: Int,
    val modelLoadMs: Long,
    val firstAudioMs: Long,
    val synthesisMs: Long,
    val computeMs: Long,
    val prefillMs: Long,
    val generationMs: Long,
    val codecMs: Long,
    val postprocessMs: Long,
    val sinkWaitMs: Long,
    val audioDurationMs: Long,
    val firstChunkAudioMs: Long,
    val steadyStateComputeMs: Long,
    val steadyStateAudioMs: Long,
    val tokensPerSecond: Double,
    val generationTokensPerSecond: Double,
    val realTimeFactor: Double,
    val computeRealTimeFactor: Double,
    val generationRealTimeFactor: Double,
    val steadyStateRealTimeFactor: Double,
)

enum class NeuTtsStage(val displayName: String) {
    TOKENIZING("tokenizing prompt"),
    PREFILLING("prefilling prompt"),
    GENERATING("generating acoustic tokens"),
    DECODING("decoding NeuCodec audio"),
    STREAMING("streaming PCM audio"),
}

sealed interface NeuTtsState {
    data object Unloaded : NeuTtsState
    data object Loading : NeuTtsState
    data class Ready(val modelLoadMs: Long) : NeuTtsState
    data class Synthesizing(
        val stage: NeuTtsStage,
        val generatedTokens: Int,
        val elapsedMs: Long,
    ) : NeuTtsState
    data object Cancelling : NeuTtsState
    data class Failed(val failure: NeuTtsFailure) : NeuTtsState
}

sealed class NeuTtsFailure(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class MissingAssets(message: String) : NeuTtsFailure(message)
    class CorruptAssets(message: String) : NeuTtsFailure(message)
    class InsufficientStorage(val requiredBytes: Long, val availableBytes: Long) : NeuTtsFailure(
        "NeuTTS needs $requiredBytes free bytes but only $availableBytes are available",
    )
    class InvalidRequest(message: String) : NeuTtsFailure(message)
    class Busy : NeuTtsFailure("NeuTTS is already running another operation")
    class Load(message: String, cause: Throwable? = null) : NeuTtsFailure(message, cause)
    class OutOfMemory(cause: Throwable? = null) : NeuTtsFailure("NeuTTS ran out of memory", cause)
    class Inference(message: String, cause: Throwable? = null) : NeuTtsFailure(message, cause)
    class Cancelled : NeuTtsFailure("NeuTTS synthesis was cancelled")
    class Download(message: String, cause: Throwable? = null) : NeuTtsFailure(message, cause)
}

fun interface NeuTtsPcmSink {
    /** Returns false to stop synthesis. PCM is 24 kHz mono signed 16-bit little-endian. */
    fun onChunk(pcm: ByteArray): Boolean
}

internal fun interface NeuTtsProgressSink {
    fun onProgress(stage: Int, generatedTokens: Int, elapsedMs: Long)
}

internal fun NeuTtsRequest.validateOrThrow() {
    if (text.isBlank()) throw NeuTtsFailure.InvalidRequest("Text cannot be empty")
    if (text.length > NeuTtsManager.MAX_TEXT_LENGTH) {
        throw NeuTtsFailure.InvalidRequest(
            "Text is limited to ${NeuTtsManager.MAX_TEXT_LENGTH} characters",
        )
    }
    if (temperature !in 0.1f..2f) {
        throw NeuTtsFailure.InvalidRequest("Temperature must be between 0.1 and 2.0")
    }
    if (topK !in 1..100) {
        throw NeuTtsFailure.InvalidRequest("Top-K must be between 1 and 100")
    }
    if (threads !in 1..6) {
        throw NeuTtsFailure.InvalidRequest("Threads must be between 1 and 6")
    }
    if (codecFramesPerChunk !in setOf(25, 50)) {
        throw NeuTtsFailure.InvalidRequest("Codec frames per chunk must be 25 or 50")
    }
}
