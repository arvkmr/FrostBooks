package com.krossreg.emotion

enum class NarrationEmotion {
    ANGRY,
    DISGUSTED,
    FEARFUL,
    HAPPY,
    NEUTRAL,
    SAD,
    SURPRISED,
}

enum class EmotionTargetKind { DIALOGUE, NARRATION }

data class EmotionTarget(
    val id: String,
    val targetText: String,
    val contextBefore: String,
    val contextAfter: String,
    val kind: EmotionTargetKind,
    val paragraphId: String = id.substringBeforeLast(':'),
)

enum class EmotionFallbackReason {
    ASSETS_MISSING,
    ASSETS_CORRUPT,
    NOT_LOADED,
    LOW_CONFIDENCE,
    LOW_MARGIN,
    EMPTY_INPUT,
    TIMED_OUT,
    CANCELLED,
    INFERENCE_FAILED,
}

data class EmotionPrediction(
    val emotion: NarrationEmotion,
    val confidence: Float,
    val margin: Float,
    val probabilities: Map<NarrationEmotion, Float>,
    val tokenizationMs: Double,
    val inferenceMs: Double,
    val fallbackReason: EmotionFallbackReason? = null,
)

data class EmotionClassifierRunMetrics(
    val targetCount: Int = 0,
    val batchSize: Int = 0,
    val cacheHits: Int = 0,
    val tokenizationMs: Double = 0.0,
    val inferenceMs: Double = 0.0,
    val fallbackCount: Int = 0,
)

data class NarrationSegment(
    val id: String,
    val chapterIndex: Int,
    val start: Int,
    val end: Int,
    val originalText: String,
    val spokenText: String,
    val paragraphId: String,
    val kind: EmotionTargetKind,
    val predictedEmotion: NarrationEmotion = NarrationEmotion.NEUTRAL,
)

data class EmotionCalibration(
    val contextWeight: Float = 0.20f,
    val confidenceThreshold: Float = 0.55f,
    val marginThreshold: Float = 0.15f,
    val calibrated: Boolean = false,
) {
    init {
        require(contextWeight in 0f..0.30f)
        require(confidenceThreshold in 0f..1f)
        require(marginThreshold in 0f..1f)
    }
}

sealed interface EmotionClassifierState {
    data object Unloaded : EmotionClassifierState
    data object Loading : EmotionClassifierState
    data object Ready : EmotionClassifierState
    data object Classifying : EmotionClassifierState
    data class Failed(val failure: EmotionClassifierFailure) : EmotionClassifierState
}

sealed class EmotionClassifierFailure(message: String, cause: Throwable? = null) : Exception(message, cause) {
    data object MissingAssets : EmotionClassifierFailure("Emotion classifier assets are missing")
    data class CorruptAsset(val fileName: String) : EmotionClassifierFailure("Corrupt classifier asset: $fileName")
    data class InsufficientStorage(val required: Long, val available: Long) :
        EmotionClassifierFailure("Need $required bytes but only $available bytes are allocatable")
    data object Busy : EmotionClassifierFailure("Emotion classifier is busy")
    data object Cancelled : EmotionClassifierFailure("Emotion classification was cancelled")
    data class LoadFailed(val detail: String, val error: Throwable? = null) :
        EmotionClassifierFailure(detail, error)
    data class InferenceFailed(val detail: String, val error: Throwable? = null) :
        EmotionClassifierFailure(detail, error)
}

internal val MODEL_LABELS = listOf(
    NarrationEmotion.ANGRY,
    NarrationEmotion.DISGUSTED,
    NarrationEmotion.FEARFUL,
    NarrationEmotion.HAPPY,
    NarrationEmotion.NEUTRAL,
    NarrationEmotion.SAD,
    NarrationEmotion.SURPRISED,
)
